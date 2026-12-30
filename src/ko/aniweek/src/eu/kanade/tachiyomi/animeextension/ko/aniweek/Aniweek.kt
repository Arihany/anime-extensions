package eu.kanade.tachiyomi.animeextension.ko.aniweek

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.fireplayerextractor.FireplayerExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.cancellation.CancellationException

@Source
abstract class Aniweek :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    @Volatile
    private var siteVersion: String? = null

    private val fireplayerExtractor by lazy { FireplayerExtractor(client, headers) }

    // The address can change in the settings, while the client and its headers are only built once
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .socketFactory(ClientHelloSplittingSocketFactory { baseUrl.toHttpUrl().host })
        .addInterceptor { chain ->
            val request = chain.request()
            if (request.header("Referer") != null) return@addInterceptor chain.proceed(request)
            chain.proceed(request.newBuilder().header("Referer", "$baseUrl/").build())
        }

    // ============================== Popular ===============================

    // The site has no popular page, only a top 10 of the anime's own section (airing, finished, movies) on every
    // details page. The home page lists each section, so one anime of each leads to all of them.
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val samples = getProps(baseUrl.toHttpUrl(), HOME_COMPONENT, "sections").sections.mapNotNull { it.items.firstOrNull() }
        val popular = coroutineScope {
            samples.map {
                async { getProps((baseUrl + pathUrl("c", it.slug)).toHttpUrl(), DETAILS_COMPONENT, "popular").popular.orEmpty() }
            }.awaitAll()
        }
        return AnimesPage(popular.flatten().distinctBy { it.slug }.map { it.toSAnime() }, false)
    }

    // =============================== Latest ===============================

    // An empty search lists every section by its last update. The airing listing is a single page of its own anime.
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = searchPageUrl(page).addQueryParameter("sort", "update-desc").build()
        return getProps(url, HOME_COMPONENT, "comics").toAnimesPage()
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = searchUrl(page, query, filters)
        val props = if (url.pathSegments.first() == "방영중") {
            getProps(url, AIRING_COMPONENT, "items")
        } else {
            getProps(url, HOME_COMPONENT, "comics")
        }
        return props.toAnimesPage()
    }

    private fun searchUrl(page: Int, query: String, filters: AnimeFilterList): HttpUrl {
        if (query.isNotBlank()) return searchPageUrl(page, query).build()

        val filterList = if (filters.isEmpty()) getFilterList() else filters
        val weekday = filterList.firstInstanceOrNull<AiringFilter>()?.selected.orEmpty()
        val year = filterList.firstInstanceOrNull<YearFilter>()?.selected.orEmpty()
        val section = filterList.firstInstanceOrNull<SectionFilter>()?.selected.orEmpty()
        val genre = filterList.firstInstanceOrNull<GenreFilter>()?.selected.orEmpty()

        return when {
            weekday.isNotBlank() -> listingUrl("방영중", page, weekday = weekday)
            genre.isNotBlank() -> genreUrl(page, genre, section, year)
            year.isNotBlank() -> listingUrl(if (section == "극장판") "극장판" else "종영", page, year = year)
            section.isNotBlank() -> listingUrl(section, page)
            else -> listingUrl("방영중", page)
        }
    }

    // The airing listing ignores genres, the search page takes them for every section
    private fun genreUrl(page: Int, genre: String, section: String, year: String): HttpUrl = searchPageUrl(page)
        .addQueryParameter("genres[]", genre)
        .apply {
            if (section.isNotBlank()) addQueryParameter("types[]", section)
            if (year.isNotBlank()) addQueryParameter("years[]", year)
        }
        .build()

    private fun searchPageUrl(page: Int, query: String = ""): HttpUrl.Builder = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment("bbs")
        .addPathSegment("search.php")
        .addQueryParameter("stx", query)
        .addQueryParameter("page", "$page")

    private fun listingUrl(path: String, page: Int = 1, year: String? = null, weekday: String? = null): HttpUrl = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment(path)
        .apply {
            if (page > 1) addQueryParameter("page", "$page")
            year?.takeIf(String::isNotBlank)?.let { addQueryParameter("year", it) }
            weekday?.takeIf(String::isNotBlank)?.let { addQueryParameter("weekday", it) }
        }
        .build()

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("텍스트 검색은 필터를 무시합니다"),
        GenreFilter(),
        SectionFilter(),
        YearFilter(),
        AnimeFilter.Header("요일을 고르면 다른 필터는 무시합니다"),
        AiringFilter(),
    )

    private class AiringFilter :
        UriPartFilter(
            "방영중 요일",
            arrayOf(
                Pair("<선택 안 함>", ""),
                Pair("일요일", "일요일"),
                Pair("월요일", "월요일"),
                Pair("화요일", "화요일"),
                Pair("수요일", "수요일"),
                Pair("목요일", "목요일"),
                Pair("금요일", "금요일"),
                Pair("토요일", "토요일"),
            ),
        )

    private class YearFilter :
        UriPartFilter(
            "연도 (종영/극장판)",
            arrayOf(Pair("<선택 안 함>", "")) +
                (Calendar.getInstance().get(Calendar.YEAR) downTo 2010).map { Pair("$it", "$it") }.toTypedArray() +
                arrayOf(
                    Pair("2005-2009", "2005-2009"),
                    Pair("2000-2004", "2000-2004"),
                    Pair("1990-1999", "1990-1999"),
                    Pair("1980-1989", "1980-1989"),
                    Pair("1979 이전", "0-1979"),
                ),
        )

    private class SectionFilter :
        UriPartFilter(
            "목록",
            arrayOf(
                Pair("<선택 안 함>", ""),
                Pair("방영중", "방영중"),
                Pair("종영", "종영"),
                Pair("극장판", "극장판"),
            ),
        )

    private open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        val selected: String get() = vals[state].second
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val page = client.get(baseUrl + anime.url).toPage()

        return SAnimeUpdate(
            anime = if (fetchDetails) page.props.comic?.toSAnime(anime.url) ?: anime else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(anime.url, page.props.episodes) else episodes,
        )
    }

    private suspend fun fetchEpisodes(animeUrl: String, firstPage: PaginatedDto<EpisodeDto>?): List<SEpisode> {
        firstPage ?: return emptyList()
        val data = firstPage.data.toMutableList()
        val baseAnimeUrl = (baseUrl + animeUrl).toHttpUrl()
        for (page in 2..firstPage.lastPage) {
            val nextUrl = baseAnimeUrl.newBuilder().setQueryParameter("page", "$page").build()
            val next = client.get(nextUrl).toPage().props.episodes
                ?: error("Failed to load episode page $page")
            data += next.data
        }
        val hasNumbers = data.any { EPISODE_HWA_REGEX.containsMatchIn(it.title) }
        return data.mapIndexed { index, episode ->
            // Among numbered episodes, the position of an OVA would be the number of another episode
            episode.toSEpisode(fallbackNumber = if (hasNumbers) NO_NUMBER else (data.size - index).toFloat())
        }
    }

    private fun ComicDto.toSAnime(url: String): SAnime = SAnime.create().apply {
        this.url = url
        title = this@toSAnime.title
        thumbnail_url = this@toSAnime.thumbnail?.takeIf(String::isNotBlank)?.let(::storageUrl)
        author = this@toSAnime.author
        artist = director
        description = this@toSAnime.description?.let {
            Jsoup.parseBodyFragment(it.replace(BR_TAG_REGEX, "\n")).wholeText()
                .replace(EXCESS_NEWLINES_REGEX, "\n\n")
                .trim()
        }
        genre = tagsString?.takeIf(String::isNotBlank)
        status = when (category) {
            "방영중" -> SAnime.ONGOING
            "종영", "극장판" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
    }

    // ============================== Episodes ==============================

    private fun EpisodeDto.toSEpisode(fallbackNumber: Float): SEpisode = SEpisode.create().apply {
        name = title
        url = pathUrl("e", slug)
        date_upload = dateFormat.tryParse(publishedAt?.take(19))
        episode_number = EPISODE_HWA_REGEX.find(title)?.groupValues?.get(1)?.toFloatOrNull()
            ?: title.trim().toFloatOrNull()
            ?: fallbackNumber
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val playing = client.get(baseUrl + episode.url).toPage().props.playing ?: return emptyList()
        val videoUrl = playing.body?.url?.takeIf {
            it.startsWith("https://") && FireplayerExtractor.isFireplayerUrl(it)
        } ?: return emptyList()
        return listOf(Hoster(hosterUrl = videoUrl, hosterName = "FirePlayer"))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val videos = fireplayerExtractor.videosFromUrl(hoster.hosterUrl, "$baseUrl/")
        val subtitleFiles = videos.flatMap { video -> video.subtitleTracks.map { it.url to (video.headers ?: headers) } }
            .toMap()
            .mapValues { (url, videoHeaders) -> subtitleFileUrl(url, videoHeaders) }
        return videos
            .map { video ->
                video.copy(subtitleTracks = video.subtitleTracks.map { Track(subtitleFiles.getValue(it.url), it.lang) })
            }
            .sortVideos()
    }

    // The subtitles are one WebVTT file inside an HLS playlist. mpv reads such a playlist anew on every seek, which
    // shows each line once more, and never again after the subtitles were turned off. The file itself works.
    private suspend fun subtitleFileUrl(url: String, headers: Headers): String {
        val playlistUrl = url.toHttpUrl()
        if (!playlistUrl.encodedPath.endsWith(".m3u8")) return url
        return try {
            client.get(playlistUrl, headers).bodyString()
                .lineSequence()
                .map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .singleOrNull()
                ?.let(playlistUrl::resolve)
                ?.toString()
                ?: url
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The video plays without its subtitles too
            url
        }
    }

    // ============================= Utilities ==============================

    // The site is an Inertia app: it sends its own scripts only the data they ask for, as JSON, if they name the version
    // of the site they were made for. That is a tenth of the page. The first page read tells the version, and an outdated
    // one is refused, so the whole page is read then.
    private suspend fun getProps(url: HttpUrl, component: String, prop: String): PropsDto {
        siteVersion?.let { version ->
            val partialHeaders = headers.newBuilder()
                .set("X-Requested-With", "XMLHttpRequest")
                .set("X-Inertia", "true")
                .set("X-Inertia-Version", version)
                .set("X-Inertia-Partial-Component", component)
                .set("X-Inertia-Partial-Data", prop)
                .build()
            client.get(url, partialHeaders, ensureSuccess = false).use { response ->
                if (response.isSuccessful && response.header("X-Inertia") != null) return response.parseAs<PageDto>().props
            }
        }
        val page = client.get(url).toPage()
        siteVersion = page.version
        return page.props
    }

    private fun PropsDto.toAnimesPage(): AnimesPage {
        comics?.let { return AnimesPage(it.data.map { item -> item.toSAnime() }, it.currentPage < it.lastPage) }
        return AnimesPage(items.map { it.toSAnime() }, false)
    }

    private fun Response.toPage(): PageDto {
        val data = useAsJsoup().selectFirst("script[data-page=app]")?.data() ?: error("Failed to parse aniweek page")
        return data.parseAs<PageDto>()
    }

    private fun ItemDto.toSAnime(): SAnime = SAnime.create().apply {
        title = this@toSAnime.title
        url = pathUrl("c", slug)
        thumbnail_url = this@toSAnime.thumbnail?.takeIf(String::isNotBlank)?.let(::storageUrl)
        genre = genres.takeIf { it.isNotEmpty() }?.joinToString()
    }

    private fun storageUrl(path: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("//") -> "https:$path"
        path.startsWith("/") -> "$baseUrl$path"
        else -> "$baseUrl/storage/$path"
    }

    private fun pathUrl(prefix: String, slug: String): String = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment(prefix)
        .apply { slug.trimStart('/').split('/').forEach(::addPathSegment) }
        .build()
        .encodedPath
        .replace("[", "%5B")
        .replace("]", "%5D")

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareBy(
                { it.videoTitle.contains("${quality}p") },
                { it.resolution ?: it.videoTitle.substringBefore("p").toIntOrNull() ?: 0 },
            ),
        ).reversed()
    }

    // =============================== Models ===============================

    @Serializable
    private class PageDto(
        val version: String? = null,
        val props: PropsDto,
    )

    @Serializable
    private class PropsDto(
        val items: List<ItemDto> = emptyList(),
        val comics: PaginatedDto<ItemDto>? = null,
        val sections: List<SectionDto> = emptyList(),
        val comic: ComicDto? = null,
        val episodes: PaginatedDto<EpisodeDto>? = null,
        val playing: PlayingDto? = null,
        val popular: List<ItemDto>? = null,
    )

    @Serializable
    private class PaginatedDto<T>(
        @SerialName("current_page") val currentPage: Int = 1,
        @SerialName("last_page") val lastPage: Int = 1,
        val data: List<T> = emptyList(),
    )

    @Serializable
    private class SectionDto(
        val items: List<ItemDto> = emptyList(),
    )

    @Serializable
    private class ItemDto(
        val slug: String,
        val title: String,
        val thumbnail: String? = null,
        val genres: List<String> = emptyList(),
    )

    @Serializable
    private class ComicDto(
        val title: String,
        val description: String? = null,
        val thumbnail: String? = null,
        val author: String? = null,
        val director: String? = null,
        val category: String? = null,
        @SerialName("tags_string") val tagsString: String? = null,
    )

    @Serializable
    private class EpisodeDto(
        val slug: String,
        val title: String,
        @SerialName("published_at") val publishedAt: String? = null,
    )

    @Serializable
    private class PlayingDto(
        val body: BodyDto? = null,
    )

    @Serializable
    private class BodyDto(
        val url: String? = null,
    )

    companion object {
        private const val HOME_COMPONENT = "contents/Home"
        private const val AIRING_COMPONENT = "contents/AniweekBoard"
        private const val DETAILS_COMPONENT = "contents/List"

        // Keeps the app from guessing a number from the name, unlike -1
        private const val NO_NUMBER = -2f
        private val EPISODE_HWA_REGEX = Regex("""(\d+(?:\.\d+)?)\s*화""")
        private val BR_TAG_REGEX = Regex("""<br\s*/?>\r?\n?""", RegexOption.IGNORE_CASE)
        private val EXCESS_NEWLINES_REGEX = Regex("""\n{3,}""")

        private val dateFormat by lazy {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }
}
