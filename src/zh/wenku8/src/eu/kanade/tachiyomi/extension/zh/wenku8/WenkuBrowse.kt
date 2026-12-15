package eu.kanade.tachiyomi.extension.zh.wenku8

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

internal data class WenkuBookPage(val books: List<WenkuBook>, val next: HttpUrl? = null) {
    val hasNextPage: Boolean get() = next != null
}

internal class WenkuBrowse(
    private val pages: WenkuPages,
    private val origin: HttpUrl,
    private val diagnostics: WenkuDiagnostics? = null,
    private val saveTags: (List<String>) -> Unit = {},
) {
    private data class SearchContinuation(val url: HttpUrl, val previousBook: WenkuBook)

    private val searchLinks = LinkedHashMap<Pair<String, Int>, SearchContinuation>(16, 0.75f, true)

    suspend fun refreshTags(): Int {
        val document = pages.get("$TAGS_PATH?charset=gbk", retryOnRateLimit = false)
        if (document.location().siteUrl().encodedPath != TAGS_PATH) structure("网站未返回标签目录")
        val tags = wenkuSiteTags(document, origin)
        if (tags.isEmpty()) structure("未识别到原站标签，已保留原列表")
        saveTags(tags)
        return tags.size
    }

    suspend fun tagged(page: Int, tag: String, mode: Int): WenkuBookPage {
        require(page > 0 && mode in 0..3 && validWenkuTag(tag))
        val encoded = URLEncoder.encode(tag, GBK.name())
        val document = pages.get("$TAGS_PATH?t=$encoded&v=$mode&page=$page&charset=gbk")
        val result = listing(document, page, isSearch = false) {
            it.encodedPath == TAGS_PATH && (it.gbkQueryParameter("t") == tag || it.queryParameter("t") == tag) &&
                (it.queryParameter("v") ?: "0") == mode.toString()
        } ?: structure("该标签下没有可识别的作品，请尝试其他标签或查看方式")
        val tags = wenkuSiteTags(document, origin)
        // Result pages can also contain just a link to the current tag.
        if (tags.size >= 10 && tag in tags) saveTags(tags)
        return result
    }

    suspend fun filtered(page: Int, query: String, onShelf: Boolean, tag: String?, mode: Int): WenkuBookPage {
        require(page > 0)
        if (!onShelf) {
            return when {
                query.isNotBlank() -> search(page, query)
                tag != null -> tagged(page, tag, mode)
                else -> popular(page)
            }
        }
        if (tag == null && query.isBlank()) return shelf(page)

        val books = shelfItems().map { it.book }.filter { it.title.contains(query.trim(), ignoreCase = true) }
        if (tag == null || books.isEmpty()) return WenkuBookPage(books)
        return taggedShelf(page, books.mapTo(mutableSetOf()) { it.path }, tag, mode)
    }

    // Only cache public tag pages. Recheck the current account's shelf for each request.
    private val tagPages = LinkedHashMap<Triple<String, Int, Int>, CachedTagPage>(16, 0.75f, true)
    private data class CachedTagPage(val result: WenkuBookPage, val since: kotlin.time.TimeMark)

    private suspend fun shelfTagPage(page: Int, tag: String, mode: Int): WenkuBookPage {
        val key = Triple(tag, mode, page)
        synchronized(tagPages) {
            tagPages[key]?.takeIf { it.since.elapsedNow().inWholeSeconds < 300 }?.let { return it.result }
        }
        val result = tagged(page, tag, mode)
        synchronized(tagPages) {
            tagPages[key] = CachedTagPage(result, kotlin.time.TimeSource.Monotonic.markNow())
            if (tagPages.size > 256) tagPages.remove(tagPages.keys.first())
        }
        return result
    }

    private suspend fun taggedShelf(page: Int, remaining: MutableSet<String>, tag: String, mode: Int): WenkuBookPage {
        var remotePage = 1
        var matchedPages = 0
        var previous: WenkuBook? = null
        while (remaining.isNotEmpty()) {
            val result = shelfTagPage(remotePage, tag, mode)
            val matches = result.books.filter { remaining.remove(it.path) }
            if (matches.isNotEmpty()) {
                matchedPages++
                if (matchedPages == page) return WenkuBookPage(matches, result.next.takeIf { remaining.isNotEmpty() })
                previous = matches.first()
            }
            if (!result.hasNextPage) break
            remotePage++
        }
        // As with search, Mihon rejects an empty append and deduplicates the previous URL.
        return WenkuBookPage(listOfNotNull(previous))
    }

    suspend fun popular(page: Int): WenkuBookPage = ranking(page, "allvisit")

    suspend fun latest(page: Int): WenkuBookPage = ranking(page, "lastupdate")

    suspend fun checkWebsiteAccess(): AccessFailure? = try {
        ranking(1, "allvisit", retryOnRateLimit = false)
        diagnostics?.result("websiteCheck", "NORMAL")
        null
    } catch (error: WenkuAccessException) {
        diagnostics?.result("websiteCheck", error.failure.name)
        error.failure
    }

    private suspend fun ranking(page: Int, sort: String, retryOnRateLimit: Boolean = true): WenkuBookPage {
        require(page > 0)
        val path = rankingPath(sort, page)
        val document = pages.get(path, retryOnRateLimit, probe = !retryOnRateLimit)
        val result = listing(document, page, isSearch = false) {
            it.encodedPath == TOPLIST && it.queryParameter("sort") == sort
        } ?: structure("未识别到排行榜书目，网站结构可能已变化")
        pages.confirmPage(document, path)
        return result
    }

    private val shelfLock = Mutex()

    suspend fun shelf(page: Int): WenkuBookPage {
        val (items, next) = shelfPage(page)
        return WenkuBookPage(items.map { it.book }, next)
    }

    private suspend fun shelfPage(page: Int): Pair<List<ShelfItem>, HttpUrl?> {
        require(page > 0)
        val path = "$SHELF?classid=0" + if (page == 1) "" else "&page=$page"
        val document = pages.get(path)
        val url = document.location().siteUrl()
        if (url.encodedPath != SHELF || (url.queryParameter("classid") ?: "0") != "0" || (url.queryParameter("page") ?: "1") != page.toString()) {
            structure("网站返回了非预期的书架页面")
        }
        val books = wenkuShelfItems(document, origin)
        val next = nextPage(document, url, page) {
            it.encodedPath == SHELF && (it.queryParameter("classid") ?: "0") == "0"
        }
        return books to next
    }

    suspend fun shelfItems(): List<ShelfItem> = buildList {
        for (page in 1..30) {
            val (items, next) = shelfPage(page)
            addAll(items)
            if (next == null) return@buildList
        }
        structure("书架分页过多，请在原站管理")
    }

    suspend fun changeShelf(item: ShelfItem, remove: Boolean, account: String): String = shelfLock.withLock {
        pages.requireShelfWrite()
        val before = shelfItems()
        val current = before.singleOrNull { it.book.path == item.book.path }
        if (remove) {
            if (item.record == null || current?.record != item.record || before.count { it.record == item.record } != 1) {
                structure("书架记录已变化或缺少记录编号，请重新选择")
            }
        } else if (before.any { it.book.path == item.book.path }) {
            return@withLock "该书已在云书架中"
        }
        if (profile() != account) structure("账号已变化，请重新选择")
        pages.writeShelf(item, remove)
        val after = shelfItems()
        if (profile() != account || after.any { it.book.path == item.book.path } == remove) {
            structure("未能确认修改结果，请刷新云书架核对")
        }
        if (remove) "已从云书架移除" else "已加入云书架"
    }

    suspend fun profile(): String? {
        val document = pages.get("$PROFILE?charset=gbk", retryOnRateLimit = false)
        return if (document.location().siteUrl().encodedPath == PROFILE) wenkuProfileName(document) else null
    }

    suspend fun search(page: Int, query: String): WenkuBookPage {
        require(page > 0)
        val keyword = query.trim()
        if (keyword.isEmpty()) return WenkuBookPage(emptyList())
        if (!GBK.newEncoder().canEncode(keyword)) structure("搜索词含网站不支持的字符")

        val continuation = synchronized(searchLinks) { searchLinks[keyword to page] }
        return try {
            search(keyword, page, continuation)
        } catch (e: WenkuAccessException) {
            diagnostics?.search(page, e.failure.name, continuation != null)
            throw e
        }
    }

    private suspend fun search(keyword: String, page: Int, continuation: SearchContinuation?): WenkuBookPage {
        val document = if (page == 1) {
            val body = FormBody.Builder(GBK)
                .add("searchtype", "articlename")
                .add("searchkey", keyword)
                .add("charset", "gbk")
                .add("Submit", "轻小说搜索")
                .build()
            pages.searchForm(keyword, body)
        } else if (continuation != null) {
            pages.get(continuation.url.toString())
        } else {
            val encoded = URLEncoder.encode(keyword, GBK.name())
            pages.get("$SEARCH?searchtype=articlename&searchkey=$encoded&page=$page")
        }
        val url = document.location().toHttpUrlOrNull()
        if (page == 1 && url != null && url.hasWenkuOrigin(origin) && WenkuParser.BOOK_PATH.matches(url.encodedPath)) {
            val book = WenkuParser.details(document, origin)
            synchronized(searchLinks) { searchLinks.keys.removeAll { it.first == keyword } }
            diagnostics?.search(page, "DETAIL", false)
            return WenkuBookPage(listOf(WenkuBook(book.title, url.encodedPath, book.coverUrl)))
        }
        val matchesSearch = { target: HttpUrl ->
            target.encodedPath == SEARCH && target.queryParameter("searchtype").let { it == null || it == "articlename" } &&
                target.gbkQueryParameter("searchkey").let { it == null || it.equals(keyword, ignoreCase = true) }
        }
        val parsed = listing(document, page, isSearch = true, matchesSearch)
        val result = if (parsed == null && continuation != null) {
            diagnostics?.search(page, "RETRY_MISSING", true)
            listing(pages.get(continuation.url.toString()), page, isSearch = true, matchesSearch)
        } else {
            parsed
        } ?: structure("未识别到搜索结果，网站结构可能已变化")
        synchronized(searchLinks) {
            if (page == 1) searchLinks.keys.removeAll { it.first == keyword }
            val nextKey = keyword to (page + 1)
            val next = result.next
            if (next == null) {
                searchLinks.remove(nextKey)
            } else {
                searchLinks[nextKey] = SearchContinuation(next, result.books.first())
                if (searchLinks.size > MAX_SEARCH_LINKS) searchLinks.remove(searchLinks.keys.first())
            }
        }
        if (result.books.isEmpty() && continuation != null) {
            diagnostics?.search(page, "EMPTY_TAIL", true)
            // Mihon treats an empty append as an error. Its paging session filters this known prior URL.
            return WenkuBookPage(listOf(continuation.previousBook))
        }
        diagnostics?.search(page, if (result.books.isEmpty()) "EMPTY" else "LIST", continuation != null)
        return result
    }

    private fun listing(
        document: Document,
        page: Int,
        isSearch: Boolean,
        matchesList: (HttpUrl) -> Boolean,
    ): WenkuBookPage? {
        val url = document.location().toHttpUrlOrNull()?.takeIf { it.hasWenkuOrigin(origin) }
            ?: structure("列表地址不符合预期")
        val formResult = isSearch && page == 1 && url.encodedPath == SEARCH_FORM
        if (!formResult && !matchesList(url)) structure("网站返回了非预期的列表页面")
        val activePage = url.queryParameter("page")
        if (activePage != null && activePage.toIntOrNull() != page) structure("网站返回了非预期的页码")

        val tables = document.select("#content table.grid").ifEmpty {
            if (isSearch) emptyList() else document.select("table.grid")
        }
        val books = tables.firstNotNullOfOrNull { table -> booksIn(table).takeIf(List<WenkuBook>::isNotEmpty) }
        if (books == null) {
            if (isSearch && emptySearch(document, tables)) return WenkuBookPage(emptyList())
            return null
        }

        return WenkuBookPage(books, nextPage(document, url, page, matchesList))
    }

    private fun booksIn(table: Element): List<WenkuBook> = table.select("a[href]")
        .mapNotNull { link ->
            val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (!url.hasWenkuOrigin(origin) || !WenkuParser.BOOK_PATH.matches(url.encodedPath)) return@mapNotNull null
            url.encodedPath to link
        }
        .groupBy({ it.first }, { it.second })
        .mapNotNull { (path, links) ->
            val title = links.firstNotNullOfOrNull { it.attr("tiptitle").trim().ifBlank { null } }
                ?: links.firstNotNullOfOrNull { it.attr("title").trim().ifBlank { null } }
                ?: links.firstNotNullOfOrNull { link -> link.text().trim().takeIf { it.isNotEmpty() && it !in READING_LINK_TEXT } }
                ?: return@mapNotNull null
            val bookId = WenkuParser.BOOK_PATH.matchEntire(path)!!.groupValues[1]
            val cover = links.firstNotNullOfOrNull { link -> link.selectFirst("img[src]")?.let { WenkuCover.fromPage(it, bookId) } }
            if (cover == null) WenkuBook(title, path) else WenkuBook(title, path, cover)
        }

    private fun nextPage(document: Document, currentUrl: HttpUrl, page: Int, matchesList: (HttpUrl) -> Boolean): HttpUrl? {
        val pager = document.selectFirst("#pagelink, div.pagelink")
        if (pager == null) {
            if (page != 1 && currentUrl.queryParameter("page") == null) structure("缺少列表分页信息，无法确认当前页")
            return null
        }
        val total = pager.selectFirst("#pagestats")?.let {
            val stats = PAGE_STATS.matchEntire(it.text())
            val current = stats?.groupValues?.get(1)?.toIntOrNull()
            val last = stats?.groupValues?.get(2)?.toIntOrNull()
            if (current != page || last == null || last < page) structure("网站返回了非预期的分页信息")
            last
        }
        val selected = pager.selectFirst("strong")?.text()?.toIntOrNull()
        if (selected != null && selected != page) structure("网站返回了非预期的页码")
        if (total == page) return null

        // Mihon requests page + 1. Only advertise a next page if the site links to it.
        val links = pager.select("a[href]").sortedByDescending { it.hasClass("next") }.mapNotNull { link ->
            val target = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (!target.hasWenkuOrigin(origin) || !matchesList(target)) return@mapNotNull null
            val targetPage = target.queryParameter("page")?.toIntOrNull() ?: return@mapNotNull null
            targetPage to target
        }
        val next = links.firstOrNull { (targetPage, _) -> targetPage > page && targetPage - page == 1 }?.second
        if (next == null && (total != null || links.any { it.first > page })) {
            structure("网站分页导航与当前页不一致")
        }
        if (page > 1 && selected == null && next == null && currentUrl.queryParameter("page") == null) {
            structure("无法确认网站返回的列表页码")
        }
        return next
    }

    private fun emptySearch(document: Document, tables: List<Element>): Boolean {
        if (document.select("#pagelink a.next[href], div.pagelink a.next[href]").isNotEmpty()) return false
        if (tables.any { table ->
                table.selectFirst("caption")?.text()?.endsWith("搜索结果") == true &&
                    table.select("td").let { cells ->
                        cells.isNotEmpty() && cells.all { it.text().isBlank() && it.children().isEmpty() }
                    }
            }
        ) {
            return true
        }

        return document.select("#content, #msgbox, .msgbox, .blockcontent, table.grid td")
            .any { region -> region.allElements.any { NO_SEARCH_RESULTS.matches(it.ownText()) } }
    }

    private fun HttpUrl.gbkQueryParameter(name: String): String? {
        val encoded = encodedQuery?.split('&')?.firstOrNull { it.substringBefore('=') == name }
            ?.substringAfter('=', "") ?: return null
        return try {
            URLDecoder.decode(encoded, GBK.name())
        } catch (_: IllegalArgumentException) {
            structure("网站返回了无法识别的搜索参数")
        }
    }

    private fun structure(message: String): Nothing = throw WenkuAccessException(AccessFailure.STRUCTURE, message)

    companion object {
        const val SEARCH_FORM = "/so.php"
        const val TOPLIST = "/modules/article/toplist.php"

        fun rankingPath(sort: String, page: Int): String = "$TOPLIST?sort=$sort&page=$page"
        const val SEARCH = "/modules/article/search.php"
        private const val MAX_SEARCH_LINKS = 64
        private val GBK = charset("GBK")
        private val PAGE_STATS = Regex("""(\d+)\s*/\s*(\d+)""")
        private val READING_LINK_TEXT = setOf("我要阅读", "阅读", "加入书架", "推荐本书")
        private val NO_SEARCH_RESULTS = Regex(
            """(?:(?:对不起|抱歉)[，,！!：:\s]*)?(?:没有(?:找到|搜索到|检索到)|未(?:找到|搜索到|检索到)|找不到|无)(?:任何)?(?:符合(?:该|您(?:的)?)?(?:搜索|查询)?(?:条件|要求)的?|相关的?)?(?:小说|作品|文章|记录|(?:搜索|查询)?结果)[！!。.]?""",
        )
    }
}
