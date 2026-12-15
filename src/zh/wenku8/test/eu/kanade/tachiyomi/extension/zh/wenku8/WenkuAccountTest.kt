package eu.kanade.tachiyomi.extension.zh.wenku8

import kotlinx.coroutines.runBlocking
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WenkuAccountTest {
    @Test
    fun `cloud shelf is unchecked on initial load and reset`() {
        val filter = Wenku8.ShelfFilter()
        assertEquals(false, filter.state)
        filter.state = true
        assertEquals(true, filter.state)
        assertEquals(false, Wenku8.ShelfFilter().state)
    }

    private val origin = "https://www.wenku8.net/".siteUrl()
    private val entry = WenkuEntry("www.wenku8.cc")
    private val states = mutableListOf<Boolean>()
    private val recovery = WenkuWebViewRecovery(origin)

    private fun pages(writable: () -> Boolean = { false }, reply: (Request) -> Response) = WenkuPages(
        OkHttpClient(), headersOf(), origin, policy = WenkuRequestPolicy(intervalMillis = 0),
        entry = { entry }, canWriteShelf = writable, recovery = recovery, recordAccount = { states.add(it) },
    ) { reply(it) }

    private fun Request.reply(html: String = "", code: Int = 200, location: String? = null) = Response.Builder()
        .request(this).protocol(Protocol.HTTP_1_1).message("test").code(code)
        .apply { if (location != null) header("Location", location) }
        .body(html.toResponseBody()).build()

    @Test
    fun `alternate entry remembers canonical redirects and leaves private pages on main site`() = runBlocking {
        val hosts = mutableListOf<String>()
        val path = WenkuBrowse.rankingPath("allvisit", 1)
        val pages = pages { request ->
            hosts += request.url.host
            if (hosts.size == 1) request.reply(code = 301, location = origin.resolve(path).toString()) else request.reply("ok")
        }
        for (privatePath in listOf(PROFILE, SHELF, "/login.php", "/so.php", "/book/42.htm?private=1")) {
            val url = origin.resolve(privatePath)!!
            assertEquals(url, entry.route(url))
        }
        pages.get(path)
        pages.get("/book/42.htm")
        assertEquals(listOf("www.wenku8.cc", origin.host, origin.host), hosts)
        assertEquals(origin.host, WenkuEntry("external.example").preferred)
    }

    @Test
    fun `unrelated redirects cannot change the selected host or log out the account`() = runBlocking {
        var count = 0
        val pages = pages { request ->
            count++
            request.reply(code = 302, location = "https://external.example/login.php")
        }
        val failure = runCatching { pages.get("/book/42.htm") }.exceptionOrNull() as WenkuAccessException
        assertEquals(AccessFailure.STRUCTURE, failure.failure)
        assertEquals(1, count)
        assertEquals(emptyList<Boolean>(), states)
    }

    @Test
    fun `profile confirms login and challenge preserves last state until explicit login redirect`() = runBlocking {
        var count = 0
        val pages = pages { request ->
            assertEquals(origin.host, request.url.host)
            when (++count) {
                1 -> request.reply("<table><tr><td class=odd>用户名：</td><td class=even>样本</td></tr></table>")
                2 -> request.reply("<title>Just a moment...</title>", 403)
                3 -> request.reply("<p>unknown</p>")
                else -> request.reply(code = 302, location = "/login.php")
            }
        }
        assertEquals("样本", wenkuProfileName(pages.get(PROFILE)))
        runCatching { pages.get(PROFILE) }
        assertEquals(origin.resolve(PROFILE), recovery.entry())
        assertNull(wenkuProfileName(pages.get(PROFILE)))
        assertEquals(listOf(true), states)
        runCatching { pages.get(SHELF) }
        assertEquals(listOf(true, false), states)
        assertEquals(origin.resolve("/login.php"), recovery.entry())
    }

    @Test
    fun `shelf uses aid not bid and ignores duplicates unrelated links and untrusted hosts`() = runBlocking {
        val pages = pages { request ->
            assertEquals(origin.resolve("$SHELF?classid=0"), request.url)
            val links = listOf("/modules/article/readbookcase.php?aid=42&bid=9", "/book/42.htm", "https://other.example/book/11.htm")
            request.reply("<table>" + links.joinToString("") {
                "<tr><td><input type=checkbox></td><td><a href='$it'>样本</a></td></tr>"
            } + "</table><a href='/book/12.htm'>推荐</a>")
        }
        assertEquals(listOf(WenkuBook("样本", "/book/42.htm")), WenkuBrowse(pages, origin).shelf(1).books)
    }

    private val profile = "<table><tr><td class=odd>用户名：</td><td class=even>测试</td></tr></table>"
    private val emptyShelf = "<select name=classlist></select>"
    private val fullShelf = emptyShelf + """<table><tr><td><input type=checkbox></td>
        <td><a href="/modules/article/readbookcase.php?aid=42&bid=91">样本</a></td></tr></table>"""
    private val sample = ShelfItem(WenkuBook("样本", "/book/42.htm"), 91)

    @Test
    fun `shelf is read only by default but remains readable`() = runBlocking {
        var requests = 0
        val client = pages { request ->
            requests++
            request.reply(fullShelf)
        }
        val browse = WenkuBrowse(client, origin)
        assertEquals(listOf(sample), browse.shelfItems())
        for (remove in listOf(true, false)) {
            val failure = runCatching { browse.changeShelf(sample, remove, "测试") }.exceptionOrNull() as WenkuAccessException
            assertEquals(AccessFailure.FORBIDDEN, failure.failure)
        }
        assertEquals(1, requests)
    }

    @Test
    fun `turning off permission during confirmation prevents submission`() = runBlocking {
        var enabled = true
        val client = pages(writable = { enabled }) { request ->
            assertNull(request.url.queryParameter("delid"))
            if (request.url.encodedPath == PROFILE) {
                enabled = false
                request.reply(profile)
            } else {
                request.reply(fullShelf)
            }
        }
        val browse = WenkuBrowse(client, origin)
        val failure = runCatching { browse.changeShelf(sample, true, "测试") }.exceptionOrNull() as WenkuAccessException
        assertEquals(AccessFailure.FORBIDDEN, failure.failure)
    }

    @Test
    fun `one confirmed write uses the correct id and verifies membership after each operation`() = runBlocking {
        var present = false
        val writes = mutableListOf<String>()
        val browse = WenkuBrowse(pages(writable = { true }) { request ->
            val url = request.url
            assertEquals(origin.host, url.host)
            when {
                url.encodedPath == PROFILE -> request.reply(profile)
                url.queryParameter("classid") == "0" -> request.reply(if (present) fullShelf else emptyShelf)
                else -> {
                    writes += url.encodedPath + "?" + url.encodedQuery
                    present = !present
                    request.reply(code = 302, location = SHELF)
                }
            }
        }, origin)
        assertEquals("已加入云书架", browse.changeShelf(sample.copy(record = null), false, "测试"))
        assertEquals("该书已在云书架中", browse.changeShelf(sample, false, "测试"))
        assertEquals("已从云书架移除", browse.changeShelf(browse.shelfItems().single(), true, "测试"))
        assertEquals(listOf("$ADD_SHELF?bid=42", "$SHELF?delid=91"), writes)
    }

    @Test
    fun `stale record and changed login never submit a deletion`() = runBlocking {
        val browse = WenkuBrowse(pages(writable = { true }) { request ->
            assertNull(request.url.queryParameter("delid"))
            request.reply(if (request.url.encodedPath == PROFILE) profile else fullShelf)
        }, origin)
        for ((item, name) in listOf(sample to "其他", sample.copy(record = 42) to "测试", sample.copy(record = null) to "测试")) {
            val error = runCatching { browse.changeShelf(item, true, name) }.exceptionOrNull() as WenkuAccessException
            assertEquals(AccessFailure.STRUCTURE, error.failure)
        }
    }

    @Test
    fun `unverified redirect and rate limit cannot report success or repeat writes`() = runBlocking {
        for (code in listOf(302, 429)) {
            var submissions = 0
            val browse = WenkuBrowse(pages(writable = { true }) { request ->
                when {
                    request.url.encodedPath == PROFILE -> request.reply(profile)
                    request.url.queryParameter("delid") == null -> request.reply(fullShelf)
                    else -> {
                        submissions++
                        request.reply(code = code, location = SHELF)
                    }
                }
            }, origin)
            val error = runCatching { browse.changeShelf(sample, true, "测试") }.exceptionOrNull() as WenkuAccessException
            assertEquals(if (code == 429) AccessFailure.RATE_LIMITED else AccessFailure.STRUCTURE, error.failure)
            assertEquals(1, submissions)
        }
    }

    @Test
    fun `normal browsing cannot be redirected into a shelf mutation`() = runBlocking {
        var count = 0
        val client = pages { request ->
            count++
            request.reply(code = 302, location = "$SHELF?delid=91")
        }
        val failure = runCatching { client.get(PROFILE) }.exceptionOrNull() as WenkuAccessException
        assertEquals(AccessFailure.STRUCTURE, failure.failure)
        assertEquals(1, count)
    }
}
