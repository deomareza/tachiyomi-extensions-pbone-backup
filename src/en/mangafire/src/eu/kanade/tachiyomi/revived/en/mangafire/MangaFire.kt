package eu.kanade.tachiyomi.revived.en.mangafire

import android.app.Application
import android.content.SharedPreferences
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.asObservableSuccess
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import eu.kanade.tachiyomi.revived.en.mangafire.MangaFireHelper.parseAs
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class MangaFire : ConfigurableSource, HttpSource() {

    override val id: Long = 8070707448070730303L

    override val name: String = "MangaFire"

    override val lang: String = "en"

    override val baseUrl: String = "https://mangafire.to"

    override val supportsLatest: Boolean = true

    override val client: OkHttpClient = network.cloudflareClient.newBuilder()
        .addInterceptor(VrfSigner().interceptor())
        // The image CDN (mfcdn*.xyz) hotlink-protects itself:
        // requests without a mangafire.to Referer get a 403.
        .addInterceptor(RefererInterceptor(baseUrl))
        .rateLimit(2)
        .build()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Accept", "application/json")

    private val langCode: String
        get() = when (lang) {
            "es-419" -> "es-la"
            "pt-BR" -> "pt-br"
            else -> lang
        }

    private val preferences: SharedPreferences by lazy {
        Injekt.get<Application>().getSharedPreferences("source_$id", 0x0000)
    }

    /**
     * LRU cache mapping author/artist names to their API ids,
     * so the tag endpoint is not hit on every search.
     */
    private val authorIdCache: LinkedHashMap<String, String?> = object : LinkedHashMap<String, String?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?): Boolean = size > 20
    }

    //region Catalog
    override fun popularMangaRequest(page: Int): Request =
        titlesRequest(page, "views_30d:desc", emptyList(), null, null)

    override fun latestUpdatesRequest(page: Int): Request =
        titlesRequest(page, "chapter_updated_at:desc", emptyList(), null, null)

    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> {
        val authorQuery = filters.filterIsInstance<AuthorFilter>()
            .firstOrNull()
            ?.state
            .orEmpty()
            .trim()

        return Observable.fromCallable { resolveAuthorId(authorQuery) }
            .map { authorId -> client.newCall(searchMangaRequest(page, query, filters, authorId)) }
            .flatMap { it.asObservableSuccess() }
            .map { searchMangaParse(it) }
    }

    override fun searchMangaParse(response: Response): MangasPage = parseMangaList(response)

    override fun popularMangaParse(response: Response): MangasPage = parseMangaList(response)

    override fun latestUpdatesParse(response: Response): MangasPage = parseMangaList(response)

    private fun parseMangaList(response: Response): MangasPage {
        val data = response.parseAs<ApiResponse<MangaDto>>()
        val hasNext = data.meta?.hasNext ?: false
        return MangasPage(data.items.map { it.toSManga() }, hasNext)
    }

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
        searchMangaRequest(page, query, filters, null)

    private fun searchMangaRequest(
        page: Int,
        query: String,
        filters: FilterList,
        authorId: String?,
    ): Request = titlesRequest(page, null, filters, query, authorId)

    /**
     * The authors/artists API parameter only accepts numeric ids, so
     * resolve the query text against /api/tags first.
     */
    private fun resolveAuthorId(query: String): String? {
        if (query.isEmpty()) return null
        return authorIdCache.getOrPut(query) {
            val response = client.newCall(tagRequest(query)).execute()
            if (!response.isSuccessful) return@getOrPut null
            response.parseAs<TagResponse>().data
                .firstOrNull { it.type == "author" || it.type == "artist" }
                ?.id
                ?.toString()
        }
    }

    private fun tagRequest(keyword: String): Request {
        val url = "$baseUrl/api/tags".toHttpUrl().newBuilder()
            .addQueryParameter("keyword", keyword)
            .build()
        return GET(url.toString())
    }

    private fun titlesRequest(
        page: Int,
        sort: String?,
        filters: List<Filter<*>>,
        query: String?,
        authorId: String?,
    ): Request {
        val url = "$baseUrl/api/titles".toHttpUrl().newBuilder().apply {
            query?.takeIf { it.isNotBlank() }?.let { addQueryParameter("keyword", it) }
            addQueryParameter("languages[]", langCode)
            authorId?.let { addQueryParameter("authors[]", it) }
            filters.filterIsInstance<UriFilter>().forEach { it.addToUri(this) }
            sort?.let {
                val parts = it.split(":")
                addQueryParameter("order[${parts[0]}]", parts[1])
            }
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "50")
            addQueryParameter("with_total", "1")
        }.build()
        return GET(url.toString())
    }
    //endregion

    //region Details
    override fun mangaDetailsRequest(manga: SManga): Request =
        GET("$baseUrl/api/titles/${getHid(manga.url)}")

    override fun mangaDetailsParse(response: Response): SManga =
        response.parseAs<MangaDetailsResponse>().data.toSManga()
    //endregion

    //region Chapters
    override fun chapterListRequest(manga: SManga): Request = chapterListRequest(manga, 1)

    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> {
        if (preferences.showAsVolumes) {
            val url = "$baseUrl/api/titles/${getHid(manga.url)}/volumes"
            return client.newCall(GET(url)).asObservableSuccess()
                .map { response ->
                    response.parseAs<ApiResponse<VolumeDto>>().items
                        .filter { it.language == langCode }
                        .map { it.toSChapter(manga.url) }
                }
        }

        return client.newCall(chapterListRequest(manga, 1)).asObservableSuccess()
            .flatMap { firstResponse ->
                // Parse once: a response body can only be read a single time.
                val first = firstResponse.parseAs<ApiResponse<ChapterDto>>()
                val lastPage = first.meta?.lastPage ?: 1
                val firstChapters = chapterListItems(first, manga.url)
                if (lastPage <= 1) {
                    Observable.just(processChapters(firstChapters))
                } else {
                    Observable.from((2..lastPage).toList())
                        .flatMap { page ->
                            client.newCall(chapterListRequest(manga, page)).asObservableSuccess()
                        }
                        .toList()
                        .map { responses ->
                            val all = firstChapters +
                                responses.flatMap { r -> chapterListItems(r.parseAs<ApiResponse<ChapterDto>>(), manga.url) }
                            processChapters(all)
                        }
                }
            }
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        throw UnsupportedOperationException("Not used")
    }

    private fun chapterListRequest(manga: SManga, page: Int): Request {
        val url = "$baseUrl/api/titles/${getHid(manga.url)}/chapters".toHttpUrl().newBuilder()
            .addQueryParameter("language", langCode)
            .addQueryParameter("sort", "number")
            .addQueryParameter("order", "desc")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", "200")
            .build()
        return GET(url.toString())
    }

    private fun chapterListItems(api: ApiResponse<ChapterDto>, mangaUrl: String): List<SChapter> =
        api.items.map { it.toSChapter(mangaUrl, langCode) }

    private fun processChapters(chapters: List<SChapter>): List<SChapter> {
        val filtered = if (preferences.officialOnly) {
            chapters.filter { it.scanlator == "official" }
        } else {
            chapters
        }
        if (!preferences.mergeChapters) return filtered
        return filtered
            .sortedBy { chapter ->
                if (preferences.preferOfficial) {
                    chapter.scanlator != "official"
                } else {
                    chapter.scanlator == "official"
                }
            }
            .distinctBy { it.chapter_number }
            .sortedByDescending { it.chapter_number }
    }
    //endregion

    //region Pages
    override fun getMangaUrl(manga: SManga): String = "$baseUrl${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl${chapter.url}"

    override fun pageListRequest(chapter: SChapter): Request {
        val last = chapter.url.substringAfterLast("/")
        val url = if (chapter.url.contains("/volume/")) {
            "$baseUrl/api/volumes/$last"
        } else {
            "$baseUrl/api/chapters/${last.substringBefore("-")}"
        }
        return GET(url)
    }

    override fun pageListParse(response: Response): List<Page> =
        response.parseAs<PagesResponse>().data.pages.mapIndexed { index, page ->
            Page(index, imageUrl = page.url)
        }

    override fun imageUrlParse(response: Response): String {
        throw UnsupportedOperationException("Not used")
    }
    //endregion

    override fun getFilterList(): FilterList = FilterList(
        AuthorFilter(),
        Filter.Separator(),
        ContentRatingFilter(preferences.contentRating),
        Filter.Separator(),
        TypeFilter(),
        Filter.Separator(),
        GenreFilter(),
        Filter.Separator(),
        ThemeFilter(),
        Filter.Separator(),
        GenreModeFilter(),
        Filter.Separator(),
        StatusFilter(),
        Filter.Separator(),
        MinChapterFilter(),
        Filter.Separator(),
        YearFromFilter(),
        YearToFilter(),
        Filter.Separator(),
        SortFilter(),
    )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val ratingValues = arrayOf("safe", "suggestive", "erotica", "pornographic")
        val ratingLabels = ratingValues.map { it.replaceFirstChar { c -> c.uppercase() } }.toTypedArray()
        screen.addPreference(
            MultiSelectListPreference(screen.context).apply {
                key = CONTENT_RATING_PREF
                title = "Content rating"
                summary = "Content rating applied to the popular and latest lists (empty = all)"
                setEntries(ratingLabels)
                setEntryValues(ratingValues)
                setDefaultValue(emptySet<String>())
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_SHOW_AS_VOLUMES
                title = "Show as volumes"
                summary = "List volumes instead of individual chapters"
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_MERGE_CHAPTERS
                title = "Merge chapters from different groups"
                summary = "Merge chapters with the same number from official and unofficial groups"
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_PREFER_OFFICIAL
                title = "Prefer official chapters"
                summary = "When merging, keep the official chapter"
                setDefaultValue(true)
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_OFFICIAL_ONLY
                title = "Official chapters only"
                summary = "Hide unofficial chapters entirely, even when they are the only version"
            },
        )
    }

    private fun getHid(url: String): String {
        val lastPart = url.removeSuffix("/").substringAfterLast("/")
        return when {
            lastPart.contains(".") -> lastPart.substringAfterLast(".")
            lastPart.contains("-") -> lastPart.substringBefore("-")
            else -> lastPart
        }
    }

    companion object {
        const val CONTENT_RATING_PREF = "mangafire_content_rating"
        const val PREF_SHOW_AS_VOLUMES = "mangafire_show_as_volumes"
        const val PREF_MERGE_CHAPTERS = "mangafire_merge_chapters"
        const val PREF_PREFER_OFFICIAL = "mangafire_prefer_official"
        const val PREF_OFFICIAL_ONLY = "mangafire_official_only"
    }
}

private val SharedPreferences.contentRating: Set<String>
    get() = getStringSet(MangaFire.CONTENT_RATING_PREF, emptySet()) ?: emptySet()

private val SharedPreferences.showAsVolumes: Boolean
    get() = getBoolean(MangaFire.PREF_SHOW_AS_VOLUMES, false)

private val SharedPreferences.mergeChapters: Boolean
    get() = getBoolean(MangaFire.PREF_MERGE_CHAPTERS, true)

private val SharedPreferences.preferOfficial: Boolean
    get() = getBoolean(MangaFire.PREF_PREFER_OFFICIAL, true)

private val SharedPreferences.officialOnly: Boolean
    get() = getBoolean(MangaFire.PREF_OFFICIAL_ONLY, false)

/**
 * Adds a Referer pointing at the site to every request that does not
 * carry one. Required for the image CDN to serve pages.
 */
private class RefererInterceptor(private val referer: String) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        return if (request.header("Referer") == null) {
            chain.proceed(request.newBuilder().header("Referer", referer).build())
        } else {
            chain.proceed(request)
        }
    }
}
