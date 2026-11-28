package eu.kanade.tachiyomi.extension.all.exhentai

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.applicationContext
import keiyoushi.utils.asJsoup
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.tryParseDate
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class ExHentai :
    KeiSource(),
    ConfigurableSource {

    override val supportsLatest = true

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ENGLISH)

    override fun OkHttpClient.Builder.configureClient() = apply {
        addNetworkInterceptor { chain ->
            val request = chain.request()
            if (request.url.host.endsWith("exhentai.org")) {
                val manual = COOKIE_KEYS.mapNotNull { key ->
                    preferences.getString(key, "")?.trim()?.takeIf { it.isNotEmpty() }?.let { key to it }
                }.toMap()
                val kept = request.header("Cookie").orEmpty()
                    .split(";")
                    .map { it.trim() }
                    .filter {
                        val name = it.substringBefore("=")
                        it.isNotEmpty() && name !in manual.keys && name != "nw"
                    }
                val cookie = (kept + manual.map { "${it.key}=${it.value}" } + "nw=1").joinToString("; ")
                chain.proceed(request.newBuilder().header("Cookie", cookie).build())
            } else {
                chain.proceed(request)
            }
        }
        rateLimit(2)
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = "login_webview"
            title = "Login via WebView"
            summary = "Abre o login do ExHentai no WebView do Mihon"
            setOnPreferenceClickListener {
                openLogin()
                true
            }
        }.also(screen::addPreference)

        COOKIE_KEYS.forEach { cookieKey ->
            EditTextPreference(screen.context).apply {
                key = cookieKey
                title = cookieKey
                dialogTitle = cookieKey
                summary = "Cookie $cookieKey from your ExHentai account"
                setDefaultValue("")
            }.also(screen::addPreference)
        }
    }

    private fun openLogin() {
        val intent = Intent().apply {
            component = ComponentName(
                applicationContext,
                "eu.kanade.tachiyomi.ui.webview.WebViewActivity",
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("url_key", "https://forums.e-hentai.org/index.php?act=Login&CODE=00")
            putExtra("source_key", id)
            putExtra("title_key", "Faça login, depois abra exhentai.org e feche")
        }
        applicationContext.startActivity(intent)
    }

    override suspend fun getPopularManga(page: Int): MangasPage = parseList(client.get("$baseUrl/popular").asJsoup(), false)

    override suspend fun getLatestUpdates(page: Int): MangasPage = getSearchMangaList(page, "", FilterList())

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addQueryParameter("f_search", query)
            .addQueryParameter("page", (page - 1).toString())
            .build()
        return parseList(client.get(url.toString()).asJsoup(), true)
    }

    private fun parseList(document: Document, paged: Boolean): MangasPage {
        val mangas = document.select("table.itg tr")
            .filter { it.selectFirst(".glink") != null }
            .map { element ->
                SManga.create().apply {
                    setUrlWithoutDomain(element.selectFirst("a[href*=/g/]")!!.attr("abs:href"))
                    title = element.selectFirst(".glink")!!.text()
                    thumbnail_url = element.selectFirst("img")?.let { img ->
                        img.attr("abs:data-src").ifEmpty { img.attr("abs:src") }
                    }
                }
            }
        val hasNext = paged && document.selectFirst("a#dnext") != null
        return MangasPage(mangas, hasNext)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val doc = client.get(getMangaUrl(manga)).asJsoup()
        return SMangaUpdate(
            manga = mangaDetailsParse(doc),
            chapters = chapterListParse(doc),
        )
    }

    private fun galleryRow(document: Document, label: String): String? = document.select("#gdd tr")
        .firstOrNull { it.selectFirst(".gdt1")?.text()?.startsWith(label) == true }
        ?.selectFirst(".gdt2")?.text()

    private fun mangaDetailsParse(document: Document): SManga = SManga.create().apply {
        setUrlWithoutDomain(document.location().substringBefore("?"))
        title = document.select("#gn").text()

        val tags = document.select("#taglist tr").flatMap { row ->
            val namespace = row.selectFirst("td.tc")?.text()?.removeSuffix(":").orEmpty()
            row.select("td a").map { namespace to it.text() }
        }
        author = tags.filter { it.first == "group" }.joinToString { it.second }.ifEmpty { null }
        artist = tags.filter { it.first == "artist" }.joinToString { it.second }.ifEmpty { null }
        genre = tags.joinToString { (namespace, tag) ->
            if (namespace.isEmpty()) tag else "$namespace:$tag"
        }

        description = buildString {
            append(document.select("#gn").text())
            document.select("#gj").text().takeIf { it.isNotEmpty() }?.let { append("\n", it) }
            append("\n\n")
            document.select("#gdc").text().takeIf { it.isNotEmpty() }?.let { append("Category: ", it, "\n") }
            galleryRow(document, "Language")?.let { append("Language: ", it, "\n") }
            galleryRow(document, "Length")?.let { append("Length: ", it, "\n") }
            galleryRow(document, "Posted")?.let { append("Posted: ", it, "\n") }
        }

        thumbnail_url = document.selectFirst("#gd1 > div")?.attr("style")?.let {
            Regex("""url\((.+?)\)""").find(it)?.groupValues?.get(1)?.trim('"', '\'')
        }
        update_strategy = UpdateStrategy.ONLY_FETCH_ONCE
        status = SManga.COMPLETED
    }

    private fun chapterListParse(document: Document): List<SChapter> = listOf(
        SChapter.create().apply {
            setUrlWithoutDomain(document.location().substringBefore("?"))
            name = "Gallery"
            date_upload = dateFormat.tryParseDate(galleryRow(document, "Posted").orEmpty())
        },
    )

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val first = client.get(getChapterUrl(chapter)).asJsoup()
        val gallery = first.location().substringBefore("?")
        val totalPages = first.select("table.ptt td a")
            .mapNotNull { it.text().toIntOrNull() }
            .maxOrNull() ?: 1

        val urls = mutableListOf<String>()
        urls += first.select("#gdt a[href*=/s/]").map { it.attr("abs:href") }
        for (p in 1 until totalPages) {
            val doc = client.get("$gallery?p=$p").asJsoup()
            urls += doc.select("#gdt a[href*=/s/]").map { it.attr("abs:href") }
        }
        return urls.mapIndexed { i, u -> Page(i, url = u) }
    }

    override suspend fun getImageUrl(page: Page): String = client.get(page.url).asJsoup().selectFirst("img#img")!!.attr("abs:src")

    companion object {
        private val COOKIE_KEYS = listOf("ipb_member_id", "ipb_pass_hash", "igneous")
    }
}
