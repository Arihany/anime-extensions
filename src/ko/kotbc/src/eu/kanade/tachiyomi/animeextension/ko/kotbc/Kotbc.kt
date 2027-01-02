package eu.kanade.tachiyomi.animeextension.ko.kotbc

import aniyomi.lib.fireplayerextractor.FireplayerExtractor
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import keiyoushi.utils.useAsJsoup
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class Kotbc : AniSource() {

    override val supportsLatest = true

    @Volatile
    private var siteVersion: String? = null

    private val fireplayerExtractor by lazy { FireplayerExtractor(client, headers) }

    // The address can change in the settings, while the client and its headers are only built once
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor { chain ->
        val request = chain.request()
        if (request.header("Referer") != null) return@addInterceptor chain.proceed(request)
        chain.proceed(request.newBuilder().header("Referer", "$baseUrl/").build())
    }

    // ============================== Listings ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = search(page, sort = "rating-desc")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = search(page)

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val listing = filters.filterIsInstance<AnimeFilter.Text>().firstOrNull { it.name == LISTING_FILTER }?.state.orEmpty()
        return search(
            page = page,
            query = query,
            // The site's menu shortens this one
            type = if (listing == "드라마") "국내드라마" else listing,
            genre = filters.firstInstanceOrNull<GenreFilter>()?.selected.orEmpty(),
            year = filters.firstInstanceOrNull<YearFilter>()?.selected.orEmpty(),
        )
    }

    // The site's home page takes everything at once, and lists every type when it gets none
    private suspend fun search(
        page: Int,
        query: String = "",
        type: String = "",
        genre: String = "",
        year: String = "",
        sort: String = "update-desc",
    ): AnimesPage {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("sort", sort)
            .addQueryParameter("page", "$page")
            .apply {
                if (query.isNotBlank()) addQueryParameter("keyword", query)
                if (type.isNotBlank()) addQueryParameter("types[]", type)
                if (genre.isNotBlank()) addQueryParameter("genres[]", genre)
                if (year.isNotBlank()) addQueryParameter("years[]", year)
            }
            .build()
        val comics = getListProps(url).comics ?: error("Failed to parse the list")
        return AnimesPage(comics.data.map { it.toSAnime() }, comics.currentPage < comics.lastPage)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        GenreFilter(),
        YearFilter(),
    )

    private fun ItemDto.toSAnime(): SAnime = SAnime.create().apply {
        title = this@toSAnime.title
        url = pathUrl(slug)
        thumbnail_url = thumbnail?.let(::storageUrl)
        genre = tagsString?.takeIf(String::isNotBlank)
    }

    // =========================== Details, episodes ========================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val props = client.get(baseUrl + anime.url).toPage().props

        return SAnimeUpdate(
            anime = if (fetchDetails) props.comic?.toSAnime(anime.url) ?: anime else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(anime.url, props.episodes) else episodes,
        )
    }

    private fun ComicDto.toSAnime(url: String): SAnime = SAnime.create().apply {
        this.url = url
        title = this@toSAnime.title
        thumbnail_url = thumbnail?.let(::storageUrl)
        background_url = background?.let(::storageUrl)
        author = director
        description = listOfNotNull(
            this@toSAnime.description?.trim()?.takeIf(String::isNotEmpty),
            listOfNotNull(
                castNames?.let { "출연: $it" },
                broadcaster?.let { "방송: $it" },
                country?.let { "국가: $it" },
                runtime?.let { "상영 시간: ${it}분" },
            ).joinToString("\n").takeIf(String::isNotEmpty),
        ).joinToString("\n\n")
        genre = tagsString?.takeIf(String::isNotBlank)
        status = if (category == MOVIE || completedAt != null) SAnime.COMPLETED else SAnime.ONGOING
    }

    private suspend fun fetchEpisodes(animeUrl: String, firstPage: PaginatedDto<EpisodeDto>?): List<SEpisode> {
        firstPage ?: return emptyList()
        val data = firstPage.data.toMutableList()
        val firstUrl = (baseUrl + animeUrl).toHttpUrl()
        for (page in 2..firstPage.lastPage) {
            val pageUrl = firstUrl.newBuilder().setQueryParameter("page", "$page").build()
            val next = client.get(pageUrl).toPage().props.episodes ?: error("Failed to load episode page $page")
            data += next.data
        }
        val hasNumbers = data.any { EPISODE_NUMBER_REGEX.containsMatchIn(it.title) }
        return data.mapIndexed { index, episode ->
            SEpisode.create().apply {
                name = episode.title
                url = animeUrl + pathUrl(episode.slug)
                date_upload = dateFormat.tryParse(episode.publishedAt?.take(19))
                episode_number = EPISODE_NUMBER_REGEX.find(episode.title)?.groupValues?.get(1)?.toFloatOrNull()
                    // Among numbered episodes, the position of a special would be the number of another episode
                    ?: if (hasNumbers) NO_NUMBER else (data.size - index).toFloat()
            }
        }
    }

    // ================================ Video ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val response = client.get(baseUrl + episode.url, ensureSuccess = false)
        if (!response.isSuccessful) {
            val waitSeconds = response.header("Retry-After")?.toIntOrNull()
            response.close()
            // The site only lets a few episodes be opened in a short time. Nothing in the WebView lifts that.
            if (response.code == 429 && waitSeconds != null) {
                throw Exception("짧은 시간에 회차를 많이 열어 사이트가 잠시 제한했습니다. ${(waitSeconds + 59) / 60}분 뒤에 다시 시도하세요")
            }
            throw HttpException(response.code)
        }
        val videoUrl = response.toPage().props.playing?.body?.url
            ?.takeIf { it.startsWith("https://") && FireplayerExtractor.isFireplayerUrl(it) }
            ?: return emptyList()
        return listOf(Hoster(hosterUrl = videoUrl, hosterName = "FirePlayer"))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = fireplayerExtractor.videosFromUrl(hoster.hosterUrl, "$baseUrl/")

    // ============================= Utilities ==============================

    // The site is an Inertia app: it sends its own scripts only the data they ask for, as JSON, if they name the version
    // of the site they were made for. The first page read tells the version, and an outdated one is refused, so the whole
    // page is read then.
    private suspend fun getListProps(url: HttpUrl): PropsDto {
        siteVersion?.let { version ->
            val partialHeaders = headers.newBuilder()
                .set("X-Requested-With", "XMLHttpRequest")
                .set("X-Inertia", "true")
                .set("X-Inertia-Version", version)
                .set("X-Inertia-Partial-Component", "contents/Home")
                .set("X-Inertia-Partial-Data", "comics")
                .build()
            client.get(url, partialHeaders, ensureSuccess = false).use { response ->
                if (response.isSuccessful && response.header("X-Inertia") != null) return response.parseAs<PageDto>().props
            }
        }
        val page = client.get(url).toPage()
        siteVersion = page.version
        return page.props
    }

    private fun Response.toPage(): PageDto {
        val data = useAsJsoup().selectFirst("script[data-page=app]")?.data() ?: error("Failed to parse the page")
        return data.parseAs<PageDto>()
    }

    private fun storageUrl(path: String): String? = when {
        path.isBlank() -> null
        path.startsWith("http") -> path
        else -> "$baseUrl/storage/${path.trimStart('/')}"
    }

    private fun pathUrl(slug: String): String = baseUrl.toHttpUrl().newBuilder()
        .addPathSegment(slug)
        .build()
        .encodedPath
        .replace("[", "%5B")
        .replace("]", "%5D")

    // =============================== Models ===============================

    @Serializable
    private class PageDto(
        val version: String? = null,
        val props: PropsDto,
    )

    @Serializable
    private class PropsDto(
        val comics: PaginatedDto<ItemDto>? = null,
        val comic: ComicDto? = null,
        val episodes: PaginatedDto<EpisodeDto>? = null,
        val playing: PlayingDto? = null,
    )

    @Serializable
    private class PaginatedDto<T>(
        @SerialName("current_page") val currentPage: Int = 1,
        @SerialName("last_page") val lastPage: Int = 1,
        val data: List<T> = emptyList(),
    )

    @Serializable
    private class ItemDto(
        val slug: String,
        val title: String,
        val thumbnail: String? = null,
        @SerialName("tags_string") val tagsString: String? = null,
    )

    @Serializable
    private class ComicDto(
        val title: String,
        val category: String? = null,
        val description: String? = null,
        val thumbnail: String? = null,
        val background: String? = null,
        val director: String? = null,
        val broadcaster: String? = null,
        @SerialName("cast_names") val castNames: String? = null,
        val country: String? = null,
        val runtime: Int? = null,
        @SerialName("completed_at") val completedAt: String? = null,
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
        // Minamo asks with it for one of the listings named in the manifest
        private const val LISTING_FILTER = "minamo.listing"

        private const val MOVIE = "영화"

        // Keeps the app from guessing a number from the name, unlike -1
        private const val NO_NUMBER = -2f
        private val EPISODE_NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)\s*[화회]""")

        private val dateFormat by lazy {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
        }
    }
}
