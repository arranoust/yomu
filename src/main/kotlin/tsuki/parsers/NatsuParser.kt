package tsuki.parsers

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.jsoup.HttpStatusException
import tsuki.InternalParsersApi
import tsuki.MangaLoaderContext
import tsuki.MangaParserAuthProvider
import tsuki.core.PagedMangaParser
import tsuki.model.ContentRating
import tsuki.model.ContentType
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaListFilterCapabilities
import tsuki.model.MangaListFilterOptions
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder
import tsuki.util.attrAsRelativeUrl
import tsuki.util.generateUid
import tsuki.util.mapNotNullToSet
import tsuki.util.parseHtml
import tsuki.util.requireSrc
import tsuki.util.src
import tsuki.util.toAbsoluteUrl
import tsuki.util.toRelativeUrl
import tsuki.util.toTitleCase
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.EnumSet

@OptIn(InternalParsersApi::class)
internal abstract class NatsuParser(
	context: MangaLoaderContext,
	source: MangaParserSource,
	override val configKeyDomain: tsuki.config.ConfigKey.Domain,
) : PagedMangaParser(context, source, 24),
	MangaParserAuthProvider {

	override fun onCreateConfig(keys: MutableCollection<tsuki.config.ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	override fun getRequestHeaders(): Headers = super.getRequestHeaders().newBuilder()
		.add("Referer", "https://$domain/")
		.add("Origin", "https://$domain")
		.build()

	override val availableSortOrders: Set<SortOrder> = EnumSet.of(
		SortOrder.UPDATED,
		SortOrder.POPULARITY,
		SortOrder.ALPHABETICAL,
		SortOrder.RATING,
	)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isMultipleTagsSupported = true,
			isTagsExclusionSupported = true,
			isSearchSupported = true,
			isSearchWithFiltersSupported = true,
		)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = fetchAvailableTags(),
		availableStates = EnumSet.of(MangaState.ONGOING, MangaState.FINISHED, MangaState.PAUSED),
		availableContentTypes = EnumSet.of(
			ContentType.MANGA,
			ContentType.MANHWA,
			ContentType.MANHUA,
			ContentType.COMICS,
			ContentType.NOVEL,
		),
	)

	override val authUrl: String = "https://$domain"
	override suspend fun isAuthorized(): Boolean = true
	override suspend fun getUsername(): String? = null

	private var nonce: String? = null

	private suspend fun getNonce(): String {
		if (nonce == null) {
			val response = webClient.httpGet("https://${domain}/wp-admin/admin-ajax.php?type=search_form&action=get_nonce")
			val html = response.parseHtml()
			nonce = html.select("input[name=search_nonce]").attr("value")
		}
		return nonce!!
	}

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		val formParts = mutableMapOf<String, String>()
		formParts["nonce"] = getNonce()
		formParts["inclusion"] = "OR"
		formParts["genre"] = if (filter.tags.isNotEmpty()) {
			JSONArray(filter.tags.map { it.key }).toString()
		} else {
			"[]"
		}
		formParts["exclusion"] = "OR"
		formParts["genre_exclude"] = if (filter.tagsExclude.isNotEmpty()) {
			JSONArray(filter.tagsExclude.map { it.key }).toString()
		} else {
			"[]"
		}
		formParts["page"] = page.toString()
		formParts["author"] = if (!filter.author.isNullOrEmpty()) {
			JSONArray(filter.author).toString()
		} else {
			"[]"
		}
		formParts["artist"] = "[]"
		formParts["project"] = "0"

		if (filter.types.isNotEmpty()) {
			val typeArray = JSONArray()
			filter.types.forEach { type ->
				when (type) {
					ContentType.MANGA -> typeArray.put("manga")
					ContentType.MANHWA -> typeArray.put("manhwa")
					ContentType.MANHUA -> typeArray.put("manhua")
					ContentType.COMICS -> typeArray.put("comic")
					ContentType.NOVEL -> typeArray.put("novel")
					else -> {}
				}
			}
			formParts["type"] = typeArray.toString()
		} else {
			formParts["type"] = "[]"
		}

		if (filter.states.isNotEmpty()) {
			val statusArray = JSONArray()
			filter.states.forEach { state ->
				when (state) {
					MangaState.ONGOING -> statusArray.put("ongoing")
					MangaState.FINISHED -> statusArray.put("completed")
					MangaState.PAUSED -> statusArray.put("on-hiatus")
					else -> {}
				}
			}
			formParts["status"] = statusArray.toString()
		} else {
			formParts["status"] = "[]"
		}

		formParts["order"] = "desc"
		formParts["orderby"] = when (order) {
			SortOrder.UPDATED -> "updated"
			SortOrder.POPULARITY -> "popular"
			SortOrder.ALPHABETICAL -> "title"
			SortOrder.RATING -> "rating"
			else -> "popular"
		}

		val query = filter.query
		if (!query.isNullOrEmpty()) {
			formParts["query"] = query
		}

		val url = "https://${domain}/wp-admin/admin-ajax.php".toHttpUrl().newBuilder()
			.addQueryParameter("action", "advanced_search")
			.build()
		val extraHeaders = Headers.Builder()
			.add("Referer", "https://${domain}/advanced-search/")
			.add("Origin", "https://${domain}")
			.build()

		val response = webClient.httpPost(url, formParts, extraHeaders)
		val doc = response.parseHtml()
		return parseMangaList(doc)
	}

	private fun parseMangaList(doc: org.jsoup.nodes.Document): List<Manga> {
		val mangaList = mutableListOf<Manga>()

		doc.select("body > div").forEach { divElement ->
			val mainLink = divElement.selectFirst("a[href*='/manga/']") ?: return@forEach
			val href = mainLink.attrAsRelativeUrl("href")

			if (href.contains("/chapter-")) return@forEach

			val title = divElement.selectFirst("a.text-base, a.text-white, h1")?.text()?.trim()
				?: mainLink.attr("title").ifEmpty { mainLink.text() }

			val coverUrl = divElement.selectFirst("img")?.src()?.stripWpSizeSuffix()

			val ratingText = divElement.selectFirst(".numscore, span.text-yellow-400")?.text()
			val rating = ratingText?.toFloatOrNull()?.let {
				if (it > 5) it / 10f else it / 5f
			} ?: RATING_UNKNOWN

			val stateText = divElement.selectFirst("span.bg-accent, p:contains(Ongoing), p:contains(Completed)")
				?.text()?.lowercase()
			val state = when {
				stateText?.contains("ongoing") == true -> MangaState.ONGOING
				stateText?.contains("completed") == true -> MangaState.FINISHED
				stateText?.contains("hiatus") == true -> MangaState.PAUSED
				else -> null
			}

			mangaList.add(
				Manga(
					id = generateUid(href),
					url = href,
					title = title,
					altTitles = emptySet(),
					publicUrl = mainLink.attr("abs:href"),
					rating = rating,
					contentRating = if (isNsfwSource) ContentRating.ADULT else null,
					coverUrl = coverUrl,
					tags = emptySet(),
					state = state,
					authors = emptySet(),
					source = source,
				),
			)
		}

		return mangaList
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()

		val mangaId = doc.selectFirst("[hx-get*='manga_id=']")
			?.attr("hx-get")
			?.substringAfter("manga_id=")
			?.substringBefore("&")
			?.trim()
			?: doc.selectFirst("input#manga_id, [data-manga-id]")
				?.let { it.attr("value").ifEmpty { it.attr("data-manga-id") } }
			?: manga.url.substringAfterLast("/manga/").substringBefore("/")

		val titleElement = doc.selectFirst("h1[itemprop=name]")
		val title = titleElement?.text() ?: manga.title

		val altTitles = titleElement?.nextElementSibling()?.text()
			?.split(',')
			?.mapNotNull { it.trim().takeIf(String::isNotBlank) }
			?.toSet()
			?: emptySet()

		val description = doc.select("div[itemprop=description]")
			.joinToString("\n\n") { it.text() }
			.trim()
			.takeIf { it.isNotBlank() }

		val coverUrl = doc.selectFirst("div[itemprop=image] > img")?.src()?.stripWpSizeSuffix()
			?: manga.coverUrl

		val tags = doc.select("a[itemprop=genre]").mapNotNullToSet { a ->
			MangaTag(
				key = a.attr("href").substringAfterLast("/genre/").removeSuffix("/"),
				title = a.text().toTitleCase(),
				source = source,
			)
		}

		val stateText = doc.select("div.space-y-2 > .flex:has(h4)")
			.find { it.selectFirst("h4")?.text()?.contains("Status", ignoreCase = true) == true }
			?.selectFirst("p.font-normal")?.text()?.lowercase()

		val state = when {
			stateText?.contains("ongoing") == true -> MangaState.ONGOING
			stateText?.contains("completed") == true -> MangaState.FINISHED
			stateText?.contains("hiatus") == true -> MangaState.PAUSED
			else -> manga.state
		}

		val authors = doc.select("div.space-y-2 > .flex:has(h4)")
			.find { it.selectFirst("h4")?.text()?.contains("Author", ignoreCase = true) == true }
			?.selectFirst("p.font-normal")?.text()
			?.split(",")
			?.map { it.trim() }
			?.toSet() ?: emptySet()

		val chapters = loadChapters(mangaId, manga.url.toAbsoluteUrl(domain))

		return manga.copy(
			title = title,
			altTitles = altTitles,
			description = description,
			coverUrl = coverUrl,
			tags = tags,
			state = state,
			authors = authors,
			chapters = chapters,
		)
	}

	private suspend fun loadChapters(
		mangaId: String,
		mangaAbsoluteUrl: String,
	): List<MangaChapter> {
		val headers = Headers.headersOf(
			"HX-Request", "true",
			"HX-Target", "chapter-list",
			"HX-Trigger", "chapter-list",
			"HX-Current-URL", mangaAbsoluteUrl,
			"Referer", mangaAbsoluteUrl,
		)

		return buildList {
			for (page in 1..50) {
				val url = "https://${domain}/wp-admin/admin-ajax.php".toHttpUrl().newBuilder()
					.addQueryParameter("manga_id", mangaId)
					.addQueryParameter("page", page.toString())
					.addQueryParameter("action", "chapter_list")
					.build()

				val chapterElements = try {
					webClient.httpGet(url, headers).parseHtml()
				} catch (e: HttpStatusException) {
					if (e.statusCode == 520) {
						break
					} else {
						throw e
					}
				}

				val response = chapterElements.select("div#chapter-list > div[data-chapter-number]")
				if (response.isEmpty()) break

				response.mapNotNullTo(this) { element ->
					val a = element.selectFirst("a") ?: return@mapNotNullTo null
					val href = a.attrAsRelativeUrl("href").takeIf { it.isNotBlank() } ?: return@mapNotNullTo null

					MangaChapter(
						id = generateUid(href),
						title = element.selectFirst("div.font-medium span")?.text() ?: "",
						url = href,
						number = element.attr("data-chapter-number").toFloatOrNull() ?: -1f,
						volume = 0,
						scanlator = null,
						uploadDate = parseDate(element.selectFirst("time")?.text()),
						branch = null,
						source = source,
					)
				}
			}
		}.reversed()
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val doc = webClient.httpGet(chapter.url.toAbsoluteUrl(domain)).parseHtml()
		return doc.select("main section section > img").map { img ->
			val url = img.requireSrc().toRelativeUrl(domain)
			MangaPage(
				id = generateUid(url),
				url = url,
				preview = null,
				source = source,
			)
		}
	}

	protected open suspend fun fetchAvailableTags(): Set<MangaTag> {
		return try {
			val response = webClient.httpGet("https://${domain}/wp-json/wp/v2/genre?per_page=100&page=1&orderby=count&order=desc")
			val jsonText = response.body.use { it.string() }
			val jsonArray = org.json.JSONArray(jsonText)
			val tags = mutableSetOf<MangaTag>()

			for (i in 0 until jsonArray.length()) {
				val item = jsonArray.getJSONObject(i)
				val slug = item.optString("slug").takeIf { it.isNotBlank() } ?: continue
				val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue

				tags += MangaTag(
					title = name.toTitleCase(),
					key = slug,
					source = source,
				)
			}
			tags
		} catch (_: Exception) {
			try {
				val doc = webClient.httpGet("https://${domain}/advanced-search/").parseHtml()
				val scriptContent = doc.select("script")
					.firstOrNull { it.data().contains("var searchTerms") }
					?.data()
					?: return emptySet()

				val jsonString = scriptContent
					.substringAfter("var searchTerms =")
					.substringBeforeLast(";")
					.trim()

				val json = org.json.JSONObject(jsonString)
				val genreObject = json.optJSONObject("genre") ?: return emptySet()
				val tags = mutableSetOf<MangaTag>()

				for (key in genreObject.keys()) {
					val item = genreObject.optJSONObject(key) ?: continue
					val taxonomy = item.optString("taxonomy")
					if (taxonomy != "genre") continue
					val slug = item.optString("slug").takeIf { it.isNotBlank() } ?: continue
					val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue

					tags += MangaTag(
						title = name.toTitleCase(),
						key = slug,
						source = source,
					)
				}
				tags
			} catch (_: Exception) {
				emptySet()
			}
		}
	}

	private fun parseDate(dateStr: String?): Long {
		if (dateStr.isNullOrEmpty()) return 0L

		return try {
			when {
				dateStr.contains("ago") -> {
					val number = Regex("""(\d+)""").find(dateStr)?.value?.toIntOrNull() ?: return 0
					val cal = Calendar.getInstance()
					when {
						dateStr.contains("min") -> cal.apply { add(Calendar.MINUTE, -number) }
						dateStr.contains("hour") -> cal.apply { add(Calendar.HOUR, -number) }
						dateStr.contains("day") -> cal.apply { add(Calendar.DAY_OF_MONTH, -number) }
						dateStr.contains("week") -> cal.apply { add(Calendar.WEEK_OF_YEAR, -number) }
						dateStr.contains("month") -> cal.apply { add(Calendar.MONTH, -number) }
						dateStr.contains("year") -> cal.apply { add(Calendar.YEAR, -number) }
						else -> cal
					}.timeInMillis
				}

				else -> {
					SimpleDateFormat("MMM dd, yyyy", sourceLocale).parse(dateStr)?.time ?: 0
				}
			}
		} catch (_: Exception) {
			0L
		}
	}

	protected companion object {
		private val WP_SIZE_SUFFIX = Regex("""-\d+x\d+\.(jpg|jpeg|png|webp)$""", RegexOption.IGNORE_CASE)

		fun String.stripWpSizeSuffix(): String = replace(WP_SIZE_SUFFIX, ".$1")
	}
}
