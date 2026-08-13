package tsuki.site.id

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import tsuki.MangaLoaderContext
import tsuki.MangaSourceParser
import tsuki.core.PagedMangaParser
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
import tsuki.util.generateUid
import tsuki.util.parseJson
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale
import java.util.TimeZone

@MangaSourceParser("SHINIGAMI", "Shinigami", "id")
internal class Shinigami(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.SHINIGAMI, 24) {

    private val apiUrl = "https://api.shngm.io"
    private val webUrl = "https://11.shinigami.asia"
    private val chapterNumberFormat = DecimalFormat("#.##", DecimalFormatSymbols.getInstance(Locale.US))
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    override val configKeyDomain = tsuki.config.ConfigKey.Domain("11.shinigami.asia")

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", CHROME_USER_AGENT)
        .add("Referer", "$webUrl/")
        .add("Origin", webUrl)
        .add("Accept", "application/json")
        .add("Accept-Language", "en-US,en;q=0.9,id;q=0.8")
        .build()

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.RATING,
        SortOrder.RATING_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
            isYearSupported = true,
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchGenres(),
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
        ),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA,
            ContentType.MANHWA,
            ContentType.MANHUA,
            ContentType.COMICS,
            ContentType.NOVEL,
        ),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "$apiUrl/v1/manga/list".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("page_size", pageSize.toString())

            val (sortParam, sortOrderParam) = when (order) {
                SortOrder.POPULARITY -> "popularity" to "desc"
                SortOrder.POPULARITY_ASC -> "popularity" to "asc"
                SortOrder.RATING -> "rating" to "desc"
                SortOrder.RATING_ASC -> "rating" to "asc"
                SortOrder.NEWEST, SortOrder.UPDATED -> "latest" to "desc"
                SortOrder.NEWEST_ASC, SortOrder.UPDATED_ASC -> "latest" to "asc"
                else -> "latest" to "desc"
            }
            addQueryParameter("sort", sortParam)
            addQueryParameter("sort_order", sortOrderParam)

            if (!filter.query.isNullOrEmpty()) {
                addQueryParameter("q", filter.query)
            }

            if (filter.tags.isNotEmpty()) {
                addQueryParameter("genre_include", filter.tags.joinToString(",") { it.key })
                addQueryParameter("genre_include_mode", "and")
            }

            if (filter.tagsExclude.isNotEmpty()) {
                addQueryParameter("genre_exclude", filter.tagsExclude.joinToString(",") { it.key })
                addQueryParameter("genre_exclude_mode", "and")
            }

            if (filter.states.isNotEmpty()) {
                val states = filter.states.mapNotNull { state ->
                    when (state) {
                        MangaState.ONGOING -> "ongoing"
                        MangaState.FINISHED -> "completed"
                        MangaState.PAUSED -> "hiatus"
                        else -> null
                    }
                }
                if (states.isNotEmpty()) {
                    addQueryParameter("status", states.joinToString(","))
                }
            }

            if (filter.types.isNotEmpty()) {
                val formats = filter.types.mapNotNull { type ->
                    when (type) {
                        ContentType.MANGA -> "manga"
                        ContentType.MANHWA -> "manhwa"
                        ContentType.MANHUA -> "manhua"
                        ContentType.COMICS -> "comic"
                        ContentType.NOVEL -> "novel"
                        else -> null
                    }
                }
                if (formats.isNotEmpty()) {
                    addQueryParameter("format", formats.joinToString(","))
                }
            }

            if (filter.year > 0) {
                addQueryParameter("release_year", filter.year.toString())
            }
        }.build()

        val json = webClient.httpGet(url).parseJson()
        val data = json.optJSONArray("data") ?: return emptyList()
        return parseMangaList(data)
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val mangaId = manga.url.substringAfterLast("/")
        val detailJson = webClient.httpGet("$apiUrl/v1/manga/detail/$mangaId").parseJson()
        val data = detailJson.optJSONObject("data") ?: return manga

        val title = data.optString("title").takeIf { it.isNotBlank() }
        val alternativeTitle = data.optString("alternative_title").takeIf { it.isNotBlank() }
        val description = data.optString("description").takeIf { it.isNotBlank() }
        val coverPortrait = data.optString("cover_portrait_url").takeIf { it.isNotBlank() }
        val coverImage = data.optString("cover_image_url").takeIf { it.isNotBlank() }
        val userRate = data.optDouble("user_rate", -1.0)

        val taxonomy = data.optJSONObject("taxonomy")
        val genres = taxonomy?.optJSONArray("Genre")?.let { parseGenres(it) } ?: emptySet()
        val authors = taxonomy?.optJSONArray("Author")?.let { parseTaxonomyNames(it) } ?: emptySet()

        val chapters = fetchChapters(mangaId)

        return manga.copy(
            title = title ?: manga.title,
            altTitles = setOfNotNull(alternativeTitle),
            description = description ?: manga.description,
            coverUrl = coverPortrait ?: coverImage ?: manga.coverUrl,
            rating = if (userRate > 0) userRate.toFloat() else RATING_UNKNOWN,
            tags = genres,
            state = parseState(data.optInt("status", -1)),
            authors = authors,
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val chapterId = chapter.url.substringAfterLast("/")
        val json = webClient.httpGet("$apiUrl/v1/chapter/detail/$chapterId").parseJson()
        val data = json.optJSONObject("data") ?: return emptyList()
        val baseUrl = data.optString("base_url").takeIf { it.isNotBlank() } ?: return emptyList()
        val chapterObject = data.optJSONObject("chapter") ?: return emptyList()
        val path = chapterObject.optString("path").takeIf { it.isNotBlank() } ?: return emptyList()
        val files = chapterObject.optJSONArray("data") ?: return emptyList()

        val pages = ArrayList<MangaPage>(files.length())
        for (i in 0 until files.length()) {
            val pageUrl = "$baseUrl$path${files.getString(i)}"
            pages.add(
                MangaPage(
                    id = generateUid(pageUrl),
                    url = pageUrl,
                    preview = null,
                    source = source,
                ),
            )
        }
        return pages
    }

    private suspend fun fetchChapters(mangaId: String): List<MangaChapter> {
        val url = "$apiUrl/v1/chapter/$mangaId/list".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", "1")
            addQueryParameter("page_size", "5000")
            addQueryParameter("sort_by", "chapter_number")
            addQueryParameter("sort_order", "asc")
        }.build()

        val json = webClient.httpGet(url).parseJson()
        val data = json.optJSONArray("data") ?: return emptyList()

        val chapters = ArrayList<MangaChapter>(data.length())
        for (i in 0 until data.length()) {
            val item = data.getJSONObject(i)
            val chapterId = item.getString("chapter_id")
            val chapterNumber = item.optDouble("chapter_number", 0.0).toFloat()
            val chapterTitle = item.optString("chapter_title").takeIf { it.isNotBlank() }
            val releaseDate = item.optString("release_date").takeIf { it.isNotBlank() }

            val formattedIndex = chapterNumberFormat.format(chapterNumber.toDouble())
            val chapterUrl = "/chapter/$chapterId"
            val chapterName = if (chapterTitle.isNullOrBlank()) {
                "Chapter $formattedIndex"
            } else {
                "Chapter $formattedIndex: $chapterTitle"
            }

            chapters.add(
                MangaChapter(
                    id = generateUid(chapterUrl),
                    title = chapterName,
                    number = chapterNumber,
                    volume = 0,
                    url = chapterUrl,
                    scanlator = null,
                    uploadDate = parseDate(releaseDate),
                    branch = null,
                    source = source,
                ),
            )
        }
        return chapters.reversed()
    }

    private fun parseMangaList(data: JSONArray): List<Manga> {
        val mangaList = ArrayList<Manga>(data.length())
        for (i in 0 until data.length()) {
            val item = data.getJSONObject(i)
            val mangaId = item.optString("manga_id").takeIf { it.isNotBlank() }
                ?: item.optString("id")
            val title = item.optString("title").takeIf { it.isNotBlank() } ?: continue
            val alternativeTitle = item.optString("alternative_title").takeIf { it.isNotBlank() }
            val description = item.optString("description").takeIf { it.isNotBlank() }
            val coverPortrait = item.optString("cover_portrait_url").takeIf { it.isNotBlank() }
            val coverImage = item.optString("cover_image_url").takeIf { it.isNotBlank() }
            val userRate = item.optDouble("user_rate", -1.0)

            val taxonomy = item.optJSONObject("taxonomy")
            val genres = taxonomy?.optJSONArray("Genre")?.let { parseGenres(it) } ?: emptySet()
            val authors = taxonomy?.optJSONArray("Author")?.let { parseTaxonomyNames(it) } ?: emptySet()

            val mangaUrl = "/series/$mangaId"
            mangaList.add(
                Manga(
                    id = generateUid(mangaId),
                    title = title,
                    altTitles = setOfNotNull(alternativeTitle),
                    url = mangaUrl,
                    publicUrl = "$webUrl$mangaUrl",
                    rating = if (userRate > 0) userRate.toFloat() else RATING_UNKNOWN,
                    contentRating = null,
                    coverUrl = coverPortrait ?: coverImage,
                    tags = genres,
                    state = parseState(item.optInt("status", -1)),
                    authors = authors,
                    source = source,
                    description = description,
                ),
            )
        }
        return mangaList
    }

    private fun parseGenres(genresArray: JSONArray): Set<MangaTag> {
        val tags = HashSet<MangaTag>()
        for (i in 0 until genresArray.length()) {
            val genreObject = genresArray.getJSONObject(i)
            val name = genreObject.optString("name").takeIf { it.isNotBlank() } ?: continue
            val slug = genreObject.optString("slug").takeIf { it.isNotBlank() } ?: continue
            tags.add(
                MangaTag(
                    title = name,
                    key = slug,
                    source = source,
                ),
            )
        }
        return tags
    }

    private fun parseTaxonomyNames(array: JSONArray): Set<String> {
        val names = HashSet<String>()
        for (i in 0 until array.length()) {
            val name = array.getJSONObject(i).optString("name").takeIf { it.isNotBlank() } ?: continue
            names.add(name)
        }
        return names
    }

    private suspend fun fetchGenres(): Set<MangaTag> {
        return try {
            val json = webClient.httpGet("$apiUrl/v1/genre/list").parseJson()
            val data = json.optJSONArray("data") ?: return emptySet()
            parseGenres(data)
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun parseState(status: Int): MangaState? = when (status) {
        1 -> MangaState.ONGOING
        2 -> MangaState.FINISHED
        3 -> MangaState.PAUSED
        else -> null
    }

    private fun parseDate(dateString: String?): Long {
        if (dateString.isNullOrBlank()) return 0L
        return try {
            dateFormat.parse(dateString)?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    companion object {
        private const val CHROME_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.7444.59 Safari/537.36"
    }
}
