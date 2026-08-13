package tsuki.site.id

import okhttp3.HttpUrl.Companion.toHttpUrl
import tsuki.InternalParsersApi
import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.model.ContentRating
import tsuki.model.ContentType
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.SortOrder
import tsuki.parsers.MangaReaderParser
import tsuki.util.attrAsRelativeUrl
import tsuki.util.attrOrNull
import tsuki.util.generateUid
import tsuki.util.mapChapters
import tsuki.util.parseHtml
import tsuki.util.parseSafe
import tsuki.util.src
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

@OptIn(InternalParsersApi::class)
@MangaSourceParser("BACAKOMIK", "BacaKomik", "id")
internal class BacaKomik(context: MangaLoaderContext) :
	MangaReaderParser(
		context,
		MangaParserSource.BACAKOMIK,
		tsuki.config.ConfigKey.Domain("bacakomik.my"),
		pageSize = 30,
		searchPageSize = 30,
	) {

	override val listUrl = "/daftar-komik"
	override val selectMangaList = "div.animepost"
	override val selectMangaListImg = "div.limit img"
	override val selectMangaListTitle = ".animposx .tt h4"
	override val selectChapter = "#chapter_list li"

	private val chapterDateFormat = SimpleDateFormat("MMM d, yyyy", Locale.US)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val query = filter.query?.trim().orEmpty()
		if (query.isEmpty()) {
			return super.getListPage(page, order, filter)
		}
		val url = "https://$domain/".toHttpUrl().newBuilder()
			.addQueryParameter("s", query)
			.build()
		return parseMangaList(webClient.httpGet(url).parseHtml())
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
				uploadDate = parseChapterDate(element.selectFirst("span.chapterdate, span.dt, span.date, td:last-child")?.text()),
				branch = null,
				source = source,
			)
		}

		return parseInfo(docs, manga, chapters)
	}

	override suspend fun fetchAvailableTags(): Set<MangaTag> {
		val doc = webClient.httpGet("https://$domain$listUrl").parseHtml()
		return doc.select("ul.dropdown-menu.c4 li input[name='genre[]']").mapNotNull { input ->
			val value = input.attr("value")
			val label = input.nextElementSibling()?.text()
			if (value.isNotBlank() && !label.isNullOrBlank()) {
				MangaTag(
					key = value,
					title = label,
					source = source,
				)
			} else {
				null
			}
		}.toSet()
	}

	override fun parseMangaList(doc: org.jsoup.nodes.Document): List<Manga> {
		return doc.select(selectMangaList).mapNotNull { element ->
			val a = element.selectFirst("a[href*=/manga/]")
				?: element.selectFirst("a[href*=/komik/]")
				?: return@mapNotNull null

			val href = a.attrAsRelativeUrl("href")
			val thumbnailUrl = element.selectFirst(selectMangaListImg)?.src()
				?.substringBeforeLast("?")
				?.stripWpSizeSuffix()
			val title = element.selectFirst(selectMangaListTitle)?.text()
				?: return@mapNotNull null

			Manga(
				id = generateUid(href),
				url = href,
				title = title,
				altTitles = emptySet(),
				publicUrl = a.attr("abs:href"),
				rating = tsuki.model.RATING_UNKNOWN,
				contentRating = null,
				coverUrl = thumbnailUrl,
				tags = emptySet(),
				state = null,
				authors = emptySet(),
				source = source,
			)
		}
	}

	override suspend fun parseInfo(
		docs: org.jsoup.nodes.Document,
		manga: Manga,
		chapters: List<MangaChapter>,
	): Manga {
		val infoElement = docs.selectFirst("div.infoanime")
		val descElement = docs.selectFirst("div.desc > .entry-content.entry-content-single")

		val tags = infoElement?.select(".infox > .genre-info > a, .infox .spe span:contains(Jenis Komik) a")
			.orEmpty()
			.mapTo(mutableSetOf()) { a ->
				MangaTag(
					key = a.attr("href").substringAfterLast('/').substringBefore('?'),
					title = a.text(),
					source = source,
				)
			}

		val statusText = docs.selectFirst(".infox .spe span:contains(Status)")?.text().orEmpty()
		val state = when {
			statusText.contains("berjalan", ignoreCase = true) -> MangaState.ONGOING
			statusText.contains("tamat", ignoreCase = true) -> MangaState.FINISHED
			else -> null
		}

		val author = docs.selectFirst(".infox .spe span:contains(Author) :not(b)")?.text()
		val artist = docs.selectFirst(".infox .spe span:contains(Artis) :not(b)")?.text()

		val descriptionText = descElement?.select("p")?.text()?.trim().orEmpty()
		val description = descriptionText.substringAfter("bercerita tentang ", descriptionText)

		return manga.copy(
			title = docs.select("#breadcrumbs li:last-child span").text().ifBlank { manga.title },
			description = description.ifBlank { null },
			state = state,
			authors = setOfNotNull(author, artist).filter { it.isNotBlank() }.toSet(),
			tags = tags.ifEmpty { manga.tags },
			coverUrl = docs.selectFirst(".thumb > img:nth-child(1)")?.src()?.substringBeforeLast("?")?.stripWpSizeSuffix() ?: manga.coverUrl,
			chapters = chapters,
			contentRating = if (isNsfwSource) ContentRating.ADULT else manga.contentRating,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val docs = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return docs.select("div:has(>img[alt*=Chapter]) img")
			.filter { element -> element.parent()?.tagName() != "noscript" }
			.mapNotNull { element ->
				val fallbackFromError = element.attrOrNull("onError")?.substringAfter("src='")?.substringBefore("';")
					?: element.attrOrNull("onerror")?.substringAfter("src='")?.substringBefore("';")
				val pageUrl = (fallbackFromError?.takeIf { it.isNotBlank() } ?: element.src())
					?.takeIf { it.isNotBlank() }
					?: return@mapNotNull null
				MangaPage(
					id = generateUid(pageUrl.toRelativeUrl(domain)),
					url = pageUrl.toRelativeUrl(domain),
					preview = null,
					source = source,
				)
			}
	}

	private fun parseChapterDate(date: String?): Long {
		date ?: return 0
		val normalized = date.lowercase()
		return when {
			normalized.contains("yang lalu") -> parseRelativeDate(normalized)
			normalized.contains("hari ini") -> Calendar.getInstance().timeInMillis
			normalized.contains("kemarin") -> Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -1) }.timeInMillis
			else -> chapterDateFormat.parseSafe(date)
		}
	}

	private fun parseRelativeDate(date: String): Long {
		val value = Regex("""(\d+)""").find(date)?.value?.toIntOrNull() ?: return 0
		return when {
			"detik" in date -> Calendar.getInstance().apply { add(Calendar.SECOND, -value) }.timeInMillis
			"menit" in date -> Calendar.getInstance().apply { add(Calendar.MINUTE, -value) }.timeInMillis
			"jam" in date -> Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, -value) }.timeInMillis
			"hari" in date -> Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -value) }.timeInMillis
			"minggu" in date -> Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -(value * 7)) }.timeInMillis
			"bulan" in date -> Calendar.getInstance().apply { add(Calendar.MONTH, -value) }.timeInMillis
			"tahun" in date -> Calendar.getInstance().apply { add(Calendar.YEAR, -value) }.timeInMillis
			else -> 0
		}
	}

	private companion object {
		private val WP_SIZE_SUFFIX = Regex("""-\d+x\d+\.(jpg|jpeg|png|webp)$""", RegexOption.IGNORE_CASE)

		private fun String.stripWpSizeSuffix(): String = replace(WP_SIZE_SUFFIX, ".$1")
	}
}
