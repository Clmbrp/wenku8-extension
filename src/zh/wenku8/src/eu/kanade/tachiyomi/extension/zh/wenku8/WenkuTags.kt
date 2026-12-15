package eu.kanade.tachiyomi.extension.zh.wenku8

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

internal const val TAGS_PATH = "/modules/article/tags.php"
internal const val TAGS_KEY = "wenku8_tag_catalog"
private val tagPattern = Regex("""[一-鿿A-Za-z0-9·+&！？・ー /-]{1,24}""")
private val presets = listOf(
    "百合", "恋爱", "校园", "青春", "奇幻", "冒险", "魔法", "战斗", "穿越", "科幻",
    "欢乐向", "悬疑", "斗智", "黑暗", "游戏", "经营", "音乐", "战争", "末日", "脑洞",
    "龙傲天", "大逃杀", "后宫", "人外", "性转", "妹妹", "女儿", "耽美", "猎奇", "JK", "JC", "NTR",
)

internal fun validWenkuTag(value: String): Boolean = value.isNotBlank() && tagPattern.matches(value) &&
    charset("GBK").newEncoder().canEncode(value)

internal fun wenkuTagOptions(saved: String?): Array<String> {
    val tags = saved.orEmpty().split('\n').filter(::validWenkuTag).distinct().take(256)
    return (
        listOf("不限") + tags.ifEmpty { presets }.sortedBy {
            when (it) {
                "百合" -> 0
                "恋爱" -> 1
                else -> 2
            }
        }
        ).toTypedArray()
}

internal fun wenkuSiteTags(document: Document, origin: HttpUrl): List<String> = document.select("ul.ultops a[href]").mapNotNull { link ->
    val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
    if (!url.hasWenkuOrigin(origin) || url.encodedPath != TAGS_PATH || url.queryParameter("t").isNullOrBlank()) return@mapNotNull null
    link.text().trim().takeIf(::validWenkuTag)
}.distinct().take(256)
