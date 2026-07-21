package tsuki.site.id

import kotlinx.coroutines.delay
import okhttp3.Headers
import tsuki.MangaLoaderContext
import tsuki.MangaParserAuthProvider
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
import okhttp3.HttpUrl.Companion.toHttpUrl
import tsuki.util.generateUid
import tsuki.util.parseJson
import org.json.JSONArray
import org.json.JSONObject
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("KOMIKCAST", "KomikCast", "id")
internal class KomikCastParser(context: MangaLoaderContext) :
    PagedMangaParser(context, MangaParserSource.KOMIKCAST, 12),
    MangaParserAuthProvider {

    private val apiUrl = "https://be.komikcast.cc"
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT)
    private val chapterNumberFormat = DecimalFormat("#.##", DecimalFormatSymbols.getInstance(Locale.US))
    private var lastRequestTime = 0L
    private val rateLimitDelay = 350L

    override val configKeyDomain = tsuki.config.ConfigKey.Domain("v3.komikcast.fit")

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
    )

    override val filterCapabilities: MangaListFilterCapabilities
        get() = MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
        )

    override suspend fun getFilterOptions() = MangaListFilterOptions(
        availableTags = GENRES,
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

    override fun getRequestHeaders(): Headers = Headers.Builder()
        .add("Referer", "https://$domain/")
        .add("Origin", "https://$domain")
        .add("Accept", "application/json")
        .add("Accept-Language", "en-US,en;q=0.9,id;q=0.8")
        .build()

    override val authUrl: String = "https://$domain"
    override suspend fun isAuthorized(): Boolean = true
    override suspend fun getUsername(): String? = null

    override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        rateLimit()

        val url = "$apiUrl/series".toHttpUrl().newBuilder().apply {
            addQueryParameter("includeMeta", "true")
            addQueryParameter("take", pageSize.toString())
            addQueryParameter("page", page.toString())

            val (sortParam, orderParam) = when (order) {
                SortOrder.POPULARITY -> "popular" to "desc"
                SortOrder.POPULARITY_ASC -> "popular" to "asc"
                SortOrder.NEWEST -> "latest" to "desc"
                SortOrder.NEWEST_ASC -> "latest" to "asc"
                SortOrder.RATING -> "rating" to "desc"
                SortOrder.RATING_ASC -> "rating" to "asc"
                else -> "latest" to "desc"
            }
            addQueryParameter("sort", sortParam)
            addQueryParameter("sortOrder", orderParam)

            if (!filter.query.isNullOrEmpty()) {
                addQueryParameter("filter", "title=like=\"${filter.query}\"")
            }

            for (tag in filter.tags) {
                addQueryParameter("genreIds", tag.key)
            }
            for (tag in filter.tagsExclude) {
                addQueryParameter("genreIds", "-${tag.key}")
            }

            for (state in filter.states) {
                val stateParam = when (state) {
                    MangaState.ONGOING -> "ongoing"
                    MangaState.FINISHED -> "completed"
                    MangaState.PAUSED -> "hiatus"
                    MangaState.ABANDONED -> "cancelled"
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
        val data = json.getJSONArray("data")
        val mangaList = ArrayList<Manga>(data.length())

        for (i in 0 until data.length()) {
            val item = data.getJSONObject(i)
            val seriesData = item.getJSONObject("data")
            val slug = seriesData.optString("slug").takeIf { it.isNotBlank() && it != "null" }
                ?: item.getInt("id").toString()
            val title = seriesData.getString("title")
            val author = seriesData.optString("author").takeIf { it.isNotBlank() && it != "null" }
            val status = seriesData.optString("status").takeIf { it.isNotBlank() && it != "null" }
            val synopsis = seriesData.optString("synopsis").takeIf { it.isNotBlank() && it != "null" }
            val coverImage = seriesData.optString("coverImage").takeIf { it.isNotBlank() && it != "null" }

            val genres = seriesData.optJSONArray("genres")?.let { genresArray ->
                parseGenres(genresArray)
            } ?: emptySet()

            mangaList.add(
                Manga(
                    id = generateUid(slug),
                    title = title,
                    altTitles = emptySet(),
                    url = "/series/$slug",
                    publicUrl = "https://$domain/series/$slug",
                    rating = RATING_UNKNOWN,
                    contentRating = null,
                    coverUrl = coverImage,
                    tags = genres,
                    state = parseState(status),
                    authors = setOfNotNull(author),
                    source = source,
                    description = synopsis,
                ),
            )
        }

        return mangaList
    }

    override suspend fun getDetails(manga: Manga): Manga {
        rateLimit()

        val slug = manga.url.substringAfterLast("/")
        val seriesUrl = "$apiUrl/series/$slug".toHttpUrl()

        val seriesJson = webClient.httpGet(seriesUrl).parseJson()
        val seriesData = seriesJson.getJSONObject("data").getJSONObject("data")

        val title = seriesData.getString("title")
        val author = seriesData.optString("author").takeIf { it.isNotBlank() && it != "null" }
        val status = seriesData.optString("status").takeIf { it.isNotBlank() && it != "null" }
        val synopsis = seriesData.optString("synopsis").takeIf { it.isNotBlank() && it != "null" }
        val coverImage = seriesData.optString("coverImage").takeIf { it.isNotBlank() && it != "null" }

        val genres = seriesData.optJSONArray("genres")?.let { genresArray ->
            parseGenres(genresArray)
        } ?: emptySet()

        val chaptersUrl = "$apiUrl/series/$slug/chapters".toHttpUrl()

        val chaptersJson = webClient.httpGet(chaptersUrl).parseJson()
        val chaptersData = chaptersJson.getJSONArray("data")
        val chapters = ArrayList<MangaChapter>(chaptersData.length())

        for (i in 0 until chaptersData.length()) {
            val chapterItem = chaptersData.getJSONObject(i)
            val chapterData = chapterItem.getJSONObject("data")
            val index = chapterData.getDouble("index").toFloat()
            val chapterTitle = chapterData.optString("title").takeIf { it.isNotBlank() && it != "null" }
            val createdAt = chapterItem.optString("createdAt").takeIf { it.isNotBlank() && it != "null" }
            val updatedAt = chapterItem.optString("updatedAt").takeIf { it.isNotBlank() && it != "null" }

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
                    uploadDate = parseDate(createdAt ?: updatedAt),
                    branch = null,
                    source = source,
                ),
            )
        }

        return manga.copy(
            title = title,
            coverUrl = coverImage,
            tags = genres,
            state = parseState(status),
            authors = setOfNotNull(author),
            description = synopsis,
            chapters = chapters.reversed(),
        )
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
        rateLimit()

        val pathSegments = chapter.url.split("/")
        val slug = pathSegments[2]
        val chapterIndex = pathSegments[4]

        val url = "$apiUrl/series/$slug/chapters/$chapterIndex".toHttpUrl()

        val json = webClient.httpGet(url).parseJson()
        val chapterData = json.getJSONObject("data").getJSONObject("data")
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

    private suspend fun rateLimit() {
        val now = System.currentTimeMillis()
        val elapsed = now - lastRequestTime
        if (elapsed < rateLimitDelay) {
            delay(rateLimitDelay - elapsed)
        }
        lastRequestTime = System.currentTimeMillis()
    }

    private fun parseGenres(genresArray: JSONArray): Set<MangaTag> {
        val tags = HashSet<MangaTag>()
        for (i in 0 until genresArray.length()) {
            val genreObj = genresArray.getJSONObject(i).getJSONObject("data")
            val name = genreObj.getString("name")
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
        "ongoing", "on going" -> MangaState.ONGOING
        "completed", "complete" -> MangaState.FINISHED
        "hiatus" -> MangaState.PAUSED
        "cancelled", "canceled" -> MangaState.ABANDONED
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
        private val GENRES = setOf(
            MangaTag("Action", "action", MangaParserSource.KOMIKCAST),
            MangaTag("Adventure", "adventure", MangaParserSource.KOMIKCAST),
            MangaTag("Comedy", "comedy", MangaParserSource.KOMIKCAST),
            MangaTag("Cooking", "cooking", MangaParserSource.KOMIKCAST),
            MangaTag("Demons", "demons", MangaParserSource.KOMIKCAST),
            MangaTag("Drama", "drama", MangaParserSource.KOMIKCAST),
            MangaTag("Ecchi", "ecchi", MangaParserSource.KOMIKCAST),
            MangaTag("Fantasy", "fantasy", MangaParserSource.KOMIKCAST),
            MangaTag("Game", "game", MangaParserSource.KOMIKCAST),
            MangaTag("Gender Bender", "gender bender", MangaParserSource.KOMIKCAST),
            MangaTag("Gore", "gore", MangaParserSource.KOMIKCAST),
            MangaTag("Harem", "harem", MangaParserSource.KOMIKCAST),
            MangaTag("Historical", "historical", MangaParserSource.KOMIKCAST),
            MangaTag("Horror", "horror", MangaParserSource.KOMIKCAST),
            MangaTag("Isekai", "isekai", MangaParserSource.KOMIKCAST),
            MangaTag("Josei", "josei", MangaParserSource.KOMIKCAST),
            MangaTag("Magic", "magic", MangaParserSource.KOMIKCAST),
            MangaTag("Martial Arts", "martial arts", MangaParserSource.KOMIKCAST),
            MangaTag("Mature", "mature", MangaParserSource.KOMIKCAST),
            MangaTag("Mecha", "mecha", MangaParserSource.KOMIKCAST),
            MangaTag("Medical", "medical", MangaParserSource.KOMIKCAST),
            MangaTag("Military", "military", MangaParserSource.KOMIKCAST),
            MangaTag("Music", "music", MangaParserSource.KOMIKCAST),
            MangaTag("Mystery", "mystery", MangaParserSource.KOMIKCAST),
            MangaTag("One-Shot", "one-shot", MangaParserSource.KOMIKCAST),
            MangaTag("Police", "police", MangaParserSource.KOMIKCAST),
            MangaTag("Psychological", "psychological", MangaParserSource.KOMIKCAST),
            MangaTag("Reincarnation", "reincarnation", MangaParserSource.KOMIKCAST),
            MangaTag("Romance", "romance", MangaParserSource.KOMIKCAST),
            MangaTag("School", "school", MangaParserSource.KOMIKCAST),
            MangaTag("School Life", "school life", MangaParserSource.KOMIKCAST),
            MangaTag("Sci-Fi", "sci-fi", MangaParserSource.KOMIKCAST),
            MangaTag("Seinen", "seinen", MangaParserSource.KOMIKCAST),
            MangaTag("Shoujo", "shoujo", MangaParserSource.KOMIKCAST),
            MangaTag("Shoujo Ai", "shoujo ai", MangaParserSource.KOMIKCAST),
            MangaTag("Shounen", "shounen", MangaParserSource.KOMIKCAST),
            MangaTag("Shounen Ai", "shounen ai", MangaParserSource.KOMIKCAST),
            MangaTag("Slice of Life", "slice of life", MangaParserSource.KOMIKCAST),
            MangaTag("Sports", "sports", MangaParserSource.KOMIKCAST),
            MangaTag("Super Power", "super power", MangaParserSource.KOMIKCAST),
            MangaTag("Supernatural", "supernatural", MangaParserSource.KOMIKCAST),
            MangaTag("Thriller", "thriller", MangaParserSource.KOMIKCAST),
            MangaTag("Tragedy", "tragedy", MangaParserSource.KOMIKCAST),
            MangaTag("Vampire", "vampire", MangaParserSource.KOMIKCAST),
            MangaTag("Webtoons", "webtoons", MangaParserSource.KOMIKCAST),
            MangaTag("4-Koma", "4-koma", MangaParserSource.KOMIKCAST),
            MangaTag("Yuri", "yuri", MangaParserSource.KOMIKCAST),
        )
    }
}
