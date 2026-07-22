package tsuki.parsers

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import tsuki.InternalParsersApi
import tsuki.MangaLoaderContext
import tsuki.core.PagedMangaParser
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaListFilterCapabilities
import tsuki.model.MangaListFilterOptions
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.SortOrder
import tsuki.model.ContentType
import tsuki.model.RATING_UNKNOWN
import tsuki.util.attrAsRelativeUrl
import tsuki.util.generateUid
import tsuki.util.mapChapters
import tsuki.util.mapNotNullToSet
import tsuki.util.oneOrThrowIfMany
import tsuki.util.parseHtml
import tsuki.util.parseSafe
import tsuki.util.src
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl
import tsuki.util.urlEncoded
import java.text.SimpleDateFormat
import java.util.EnumSet

@OptIn(InternalParsersApi::class)
internal abstract class MangaReaderParser(
	context: MangaLoaderContext,
	source: MangaParserSource,
	override val configKeyDomain: tsuki.config.ConfigKey.Domain,
	pageSize: Int = 20,
	searchPageSize: Int = pageSize,
) : PagedMangaParser(context, source, pageSize, searchPageSize) {

	abstract val listUrl: String
	abstract val selectMangaList: String
	abstract val selectMangaListImg: String
	abstract val selectMangaListTitle: String
	abstract val selectChapter: String

	open val selectPage: String = "div#readerarea img"
	open val detailsDescriptionSelector: String = ".entry-content.entry-content-single"
	open val datePattern: String = "MMM d, yyyy"

	override fun onCreateConfig(keys: MutableCollection<tsuki.config.ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
		SortOrder.NEWEST,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
			isMultipleTagsSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
		),
	)

	private val dateFormat: SimpleDateFormat
		get() = SimpleDateFormat(datePattern, sourceLocale)

	protected open suspend fun fetchAvailableTags(): Set<tsuki.model.MangaTag> = emptySet()

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val url = buildString {
			append("https://")
			append(domain)
			append(listUrl)
			append('/')
			if (page > 1) {
				append("page/")
				append(page)
				append('/')
			}
		}
		val httpUrl = url.toHttpUrl().newBuilder().apply {
			addQueryParameter(
				"order",
				when (order) {
					SortOrder.ALPHABETICAL -> "title"
					SortOrder.ALPHABETICAL_DESC -> "titlereverse"
					SortOrder.UPDATED -> "update"
					SortOrder.NEWEST -> "latest"
					SortOrder.POPULARITY -> "popular"
					else -> ""
				},
			)
			filter.query?.let { addQueryParameter("title", it) }
			filter.states.oneOrThrowIfMany()?.let {
				addQueryParameter(
					"status",
					when (it) {
						MangaState.FINISHED -> "completed"
						MangaState.ONGOING -> "ongoing"
						else -> ""
					},
				)
			}
			filter.types.oneOrThrowIfMany()?.let {
				addQueryParameter(
					"type",
					when (it) {
						ContentType.MANGA -> "Manga"
						ContentType.MANHWA -> "Manhwa"
						ContentType.MANHUA -> "Manhua"
						ContentType.COMICS -> "Comic"
						else -> ""
					},
				)
			}
			filter.tags.forEach { tag ->
				addQueryParameter("genre[]", tag.key)
			}
		}.build()

		return parseMangaList(webClient.httpGet(httpUrl).parseHtml())
	}

	open fun parseMangaList(doc: Document): List<Manga> {
		return doc.select(selectMangaList).mapNotNull { element ->
		val a = element.selectFirst("a[href*=/manga/]")
			?: element.selectFirst("a[href*=/comic/]")
			?: element.selectFirst("a[href*=/komik/]")
			?: return@mapNotNull null

			val href = a.attrAsRelativeUrl("href")
			val thumbnailUrl = element.selectFirst(selectMangaListImg)?.src()
				?.substringBeforeLast("?")
			val title = element.selectFirst(selectMangaListTitle)?.text()
				?: return@mapNotNull null

			Manga(
				id = generateUid(href),
				url = href,
				title = title,
				altTitles = emptySet(),
				publicUrl = a.attr("abs:href"),
				rating = RATING_UNKNOWN,
				contentRating = null,
				coverUrl = thumbnailUrl,
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val docs = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val chapters = docs.select(selectChapter).mapChapters(reversed = true) { i, element ->
			val a = element.selectFirst("a") ?: return@mapChapters null
			val chapterUrl = a.attrAsRelativeUrl("href")
			val chapterName = a.text()
			val parsedNumber = Regex("""chapter\s+([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
				.find(chapterName)
				?.groupValues
				?.getOrNull(1)
				?.toFloatOrNull()

			MangaChapter(
				id = generateUid(chapterUrl),
				title = chapterName,
				url = chapterUrl,
				number = parsedNumber ?: (i + 1f),
				volume = 0,
				scanlator = null,
				uploadDate = dateFormat.parseSafe(element.selectFirst("span.chapterdate, span.dt, span.date, td:last-child")?.text()),
				branch = null,
				source = source,
			)
		}

		return parseInfo(docs, manga, chapters)
	}

	protected open suspend fun parseInfo(
		docs: Document,
		manga: Manga,
		chapters: List<MangaChapter>,
	): Manga {
		val tags = docs.select("a[href*=/genre/], a[href*=/tag/]").mapNotNullToSet { a ->
			val key = a.attr("href")
				.substringAfterLast("/genre/", "")
				.substringAfterLast("/tag/", "")
				.substringBefore("/")
				.trim()
				.ifBlank { return@mapNotNullToSet null }
			tsuki.model.MangaTag(
				key = key,
				title = a.text().trim(),
				source = source,
			)
		}

		val stateText = docs.selectFirst(".infox .spe span:contains(Status), .tsinfo .imptdt:contains(Status) i, table.inftable tr:has(td:contains(Status)) td:last-child")
			?.text()?.lowercase()
		val state = when {
			stateText?.contains("ongoing") == true -> MangaState.ONGOING
			stateText?.contains("completed") == true || stateText?.contains("tamat") == true -> MangaState.FINISHED
			stateText?.contains("hiatus") == true -> MangaState.PAUSED
			else -> null
		}

		val author = docs.selectFirst(".infox .spe span:contains(Author) :not(b), table.inftable tr:has(td:contains(Author)) td:last-child, table.inftable tr:has(td:contains(Pengarang)) td:last-child")
			?.text()

		val description = docs.selectFirst(detailsDescriptionSelector)?.text()?.trim()

		return manga.copy(
			title = docs.selectFirst("#breadcrumbs li:last-child span, .entry-title")?.text()?.ifBlank { null } ?: manga.title,
			description = description,
			state = state ?: manga.state,
			authors = setOfNotNull(author).filter { it.isNotBlank() }.toSet(),
			tags = tags.ifEmpty { manga.tags },
			chapters = chapters,
			coverUrl = docs.selectFirst(".thumb img, .wp-post-image, div.ims > img, .infoanime img")?.src()?.substringBeforeLast("?") ?: manga.coverUrl,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val docs = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return docs.select(selectPage).mapNotNull { img ->
			val url = img.src() ?: return@mapNotNull null
			MangaPage(
				id = generateUid(url.toRelativeUrl(domain)),
				url = url.toRelativeUrl(domain),
				preview = null,
				source = source,
			)
		}
	}
}
