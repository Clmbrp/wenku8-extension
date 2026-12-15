package eu.kanade.tachiyomi.extension.zh.wenku8

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

internal const val PROFILE = "/userdetail.php"
internal const val SHELF = "/modules/article/bookcase.php"
internal const val SHELF_WRITE_KEY = "wenku8_allow_shelf_writes"
internal const val ACCOUNT_KEY = "wenku8_account_seen"
internal const val ENTRY_KEY = "wenku8_entry_host"
internal val ENTRY_HOSTS = listOf("www.wenku8.net", "www.wenku8.cc", "www.wenku8.com")

// Only public navigation uses alternate entry points. Account and search always use the main site.
internal class WenkuEntry(host: String?) {
    val preferred = host?.takeIf { it in ENTRY_HOSTS } ?: ENTRY_HOSTS.first()

    @Volatile private var redirected = false

    fun route(url: HttpUrl): HttpUrl {
        if (redirected || url.host != ENTRY_HOSTS.first() || !url.isHttps || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null
        ) {
            return url
        }
        val path = url.encodedPath
        val publicPage = url.query == null && (
            path == "/" || WenkuParser.BOOK_PATH.matches(path) ||
                WenkuParser.CATALOG_PATH.matches(path) || WENKU_CHAPTER_PATH.matches(path)
            )
        val ranking = path == WenkuBrowse.TOPLIST && url.encodedQuery?.matches(RANKING) == true
        return if (publicPage || ranking) url.newBuilder().host(preferred).build() else url
    }

    fun canonicalRedirect(from: HttpUrl, to: HttpUrl): Boolean {
        if (from == to || route(to) != from) return false
        redirected = true
        return true
    }

    companion object {
        private val RANKING = Regex("sort=(allvisit|lastupdate)&page=[1-9][0-9]*")
    }
}

internal fun wenkuProfileName(document: Document): String? = document.select("tr").firstNotNullOfOrNull { row ->
    val label = row.selectFirst("td.odd")?.text()?.trimEnd('：', ':', ' ')
    if (label != "用户名" && label != "用戶名") return@firstNotNullOfOrNull null
    row.selectFirst("td.even")?.text()?.trim()?.takeIf { it.isNotBlank() && it.length <= 64 }
}

internal const val ADD_SHELF = "/modules/article/addbookcase.php"

internal data class ShelfItem(val book: WenkuBook, val record: Long?)

internal fun wenkuShelfItems(document: Document, origin: HttpUrl): List<ShelfItem> {
    val books = document.select("tr:has(input[type=checkbox])").mapNotNull { row ->
        row.select("a[href]").firstNotNullOfOrNull { link ->
            val url = link.absUrl("href").toHttpUrlOrNull() ?: return@firstNotNullOfOrNull null
            if (!url.hasWenkuOrigin(origin)) return@firstNotNullOfOrNull null
            val id = if (url.encodedPath == "/modules/article/readbookcase.php") {
                url.queryParameter("aid")?.toLongOrNull()?.takeIf { it > 0 }
            } else {
                WenkuParser.BOOK_PATH.matchEntire(url.encodedPath)?.groupValues?.get(1)?.toLongOrNull()
            } ?: return@firstNotNullOfOrNull null
            val title = link.text().trim().ifEmpty { return@firstNotNullOfOrNull null }
            val record = if (url.encodedPath == "/modules/article/readbookcase.php") {
                url.queryParameterValues("bid").singleOrNull()?.toLongOrNull()?.takeIf { it > 0 }
            } else {
                null
            }
            ShelfItem(WenkuBook(title, "/book/$id.htm"), record)
        }
    }.distinctBy { it.book.path }
    if (books.isEmpty() && (
            document.selectFirst("select[name=classlist]") == null ||
                document.selectFirst("td input[type=checkbox]") != null
            )
    ) {
        throw WenkuAccessException(AccessFailure.STRUCTURE, "未识别到云书架，请在来源 WebView 确认登录状态")
    }
    return books
}
