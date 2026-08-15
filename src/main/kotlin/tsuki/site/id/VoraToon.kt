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

@MangaSourceParser("VORATOON", "VoraToon", "id")
internal class VoraToon(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.VORATOON, 30) {

    private val apiUrl = "https://api.voratoon.com"
    private val webUrl = "https://v1.voratoon.com"
    private val chapterNumberFormat = DecimalFormat("#.##", DecimalFormatSymbols.getInstance(Locale.US))
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT)

    override val configKeyDomain = tsuki.config.ConfigKey.Domain("v1.voratoon.com")

    override fun onCreateConfig(keys: MutableCollection<tsuki.config.ConfigKey<*>>) {
        super.onCreateConfig(keys)
        keys.add(userAgentKey)
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.NEWEST,
        SortOrder.NEWEST_ASC,
        SortOrder.RATING,
        SortOrder.RATING_ASC,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
        )

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("User-Agent", CHROME_USER_AGENT)
        .add("Referer", "$webUrl/")
        .add("Origin", webUrl)
        .add("Accept", "application/json")
        .add("Accept-Language", "en-US,en;q=0.9,id;q=0.8")
        .build()

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = fetchGenres(),
        availableStates = EnumSet.of(
            MangaState.ONGOING,
            MangaState.FINISHED,
            MangaState.PAUSED,
            MangaState.ABANDONED,
        ),
        availableContentTypes = EnumSet.of(
            ContentType.MANGA,
            ContentType.MANHWA,
            ContentType.MANHUA,
        ),
    )

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "$apiUrl/series".toHttpUrl().newBuilder().apply {
            addQueryParameter("includeMeta", "true")
            addQueryParameter("take", pageSize.toString())
            addQueryParameter("page", page.toString())

            val (sortParam, orderParam) = when (order) {
                SortOrder.POPULARITY -> "totalViews" to "desc"
                SortOrder.POPULARITY_ASC -> "totalViews" to "asc"
                SortOrder.NEWEST -> "latest" to "desc"
                SortOrder.NEWEST_ASC -> "latest" to "asc"
                SortOrder.RATING -> "rating" to "desc"
                SortOrder.RATING_ASC -> "rating" to "asc"
                SortOrder.ALPHABETICAL -> "title" to "asc"
                SortOrder.ALPHABETICAL_DESC -> "title" to "desc"
                else -> "latest" to "desc"
            }
            addQueryParameter("sort", sortParam)
            addQueryParameter("sortOrder", orderParam)

            if (!filter.query.isNullOrEmpty()) {
                addQueryParameter("title", filter.query)
            }

            for (state in filter.states) {
                val stateParam = when (state) {
                    MangaState.ONGOING -> "ongoing"
                    MangaState.FINISHED -> "completed"
                    MangaState.PAUSED -> "hiatus"
                    MangaState.ABANDONED -> "canceled"
                    else -> continue
                }
                addQueryParameter("status", stateParam)
            }

            for (type in filter.types) {
                val typeParam = when (type) {
                    ContentType.MANGA -> "manga"
                    ContentType.MANHWA -> "manhwa"
                    ContentType.MANHUA -> "manhua"
                    else -> continue
                }
                addQueryParameter("format", typeParam)
            }
        }.build()

        val json = webClient.httpGet(url).parseJson()
        val data = json.optJSONArray("data") ?: return emptyList()
        return parseMangaList(data)
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val slug = manga.url.substringAfterLast("/")
        val detailJson = webClient.httpGet("$apiUrl/series/$slug").parseJson()
        val data = detailJson.optJSONObject("data") ?: return manga

        val title = data.optString("title").takeIf { it.isNotBlank() }
        val nativeTitle = data.optString("nativeTitle").takeIf { it.isNotBlank() }
        val description = data.optString("synopsis").takeIf { it.isNotBlank() }
        val coverUrl = data.optString("coverImage").takeIf { it.isNotBlank() }
        val author = data.optString("author").takeIf { it.isNotBlank() }
        val status = data.optString("status").takeIf { it.isNotBlank() }
        val genres = data.optJSONArray("genres")?.let { parseGenres(it) } ?: emptySet()

        val chapters = fetchChapters(slug)

        return manga.copy(
            title = title ?: manga.title,
            altTitles = setOfNotNull(nativeTitle),
            description = description ?: manga.description,
            coverUrl = coverUrl ?: manga.coverUrl,
            rating = parseRating(data.opt("rating")),
            tags = genres,
            state = parseState(status),
            authors = setOfNotNull(author),
            chapters = chapters,
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        val pathSegments = chapter.url.split("/")
        val slug = pathSegments[2]
        val chapterIndex = pathSegments[4]

        val json = webClient.httpGet("$apiUrl/series/$slug/chapters/$chapterIndex").parseJson()
        val data = json.optJSONObject("data") ?: return emptyList()
        val chapterData = data.optJSONObject("data") ?: return emptyList()
        val images = chapterData.optJSONArray("images") ?: return emptyList()

        val pages = ArrayList<MangaPage>(images.length())
        for (i in 0 until images.length()) {
            val imageUrl = images.getString(i)
            pages.add(
                MangaPage(
                    id = generateUid(imageUrl),
                    url = imageUrl,
                    preview = null,
                    source = source,
                ),
            )
        }
        return pages
    }

    private suspend fun fetchChapters(slug: String): List<MangaChapter> {
        val json = webClient.httpGet("$apiUrl/series/$slug/chapters").parseJson()
        val data = json.optJSONArray("data") ?: return emptyList()

        val chapters = ArrayList<MangaChapter>(data.length())
        for (i in 0 until data.length()) {
            val item = data.getJSONObject(i)
            val chapterData = item.optJSONObject("data") ?: continue
            val index = chapterData.optDouble("index", 0.0).toFloat()
            val chapterTitle = chapterData.optString("title").takeIf { it.isNotBlank() }
            val createdAt = item.optString("createdAt").takeIf { it.isNotBlank() }

            val formattedIndex = chapterNumberFormat.format(index.toDouble())
            val chapterUrl = "/series/$slug/chapter/$formattedIndex"
            val chapterName = if (chapterTitle.isNullOrBlank()) {
                "Chapter $formattedIndex"
            } else {
                "Chapter $formattedIndex: $chapterTitle"
            }

            chapters.add(
                MangaChapter(
                    id = generateUid(chapterUrl),
                    title = chapterName,
                    number = index,
                    volume = 0,
                    url = chapterUrl,
                    scanlator = null,
                    uploadDate = parseDate(createdAt),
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
            val seriesData = item.optJSONObject("data") ?: continue
            val slug = seriesData.optString("slug").takeIf { it.isNotBlank() } ?: continue
            val title = seriesData.optString("title").takeIf { it.isNotBlank() } ?: continue
            val nativeTitle = seriesData.optString("nativeTitle").takeIf { it.isNotBlank() }
            val description = seriesData.optString("synopsis").takeIf { it.isNotBlank() }
            val coverUrl = seriesData.optString("coverImage").takeIf { it.isNotBlank() }
            val author = seriesData.optString("author").takeIf { it.isNotBlank() }
            val status = seriesData.optString("status").takeIf { it.isNotBlank() }
            val genres = seriesData.optJSONArray("genres")?.let { parseGenres(it) } ?: emptySet()

            val mangaUrl = "/series/$slug"
            mangaList.add(
                Manga(
                    id = generateUid(slug),
                    title = title,
                    altTitles = setOfNotNull(nativeTitle),
                    url = mangaUrl,
                    publicUrl = "$webUrl$mangaUrl",
                    rating = parseRating(seriesData.opt("rating")),
                    contentRating = null,
                    coverUrl = coverUrl,
                    tags = genres,
                    state = parseState(status),
                    authors = setOfNotNull(author),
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
            val genreData = genresArray.getJSONObject(i).optJSONObject("data") ?: continue
            val name = genreData.optString("name").takeIf { it.isNotBlank() } ?: continue
            tags.add(
                MangaTag(
                    title = name,
                    key = name.lowercase().trim(),
                    source = source,
                ),
            )
        }
        return tags
    }

    private fun parseState(status: String?): MangaState? = when (status?.lowercase()) {
        "ongoing" -> MangaState.ONGOING
        "completed" -> MangaState.FINISHED
        "hiatus" -> MangaState.PAUSED
        "canceled", "cancelled" -> MangaState.ABANDONED
        else -> null
    }

    private fun parseRating(value: Any?): Float {
        return when (value) {
            is Number -> value.toFloat()
            is String -> value.toFloatOrNull()
            else -> null
        }?.takeIf { it > 0 } ?: RATING_UNKNOWN
    }

    private suspend fun fetchGenres(): Set<MangaTag> {
        return try {
            val json = webClient.httpGet("$apiUrl/genres").parseJson()
            val data = json.optJSONArray("data") ?: return emptySet()
            parseGenres(data)
        } catch (_: Exception) {
            emptySet()
        }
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
