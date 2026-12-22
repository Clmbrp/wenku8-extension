package eu.kanade.tachiyomi.extension.zh.wenku8

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.text.InputType
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun wenkuReadingStyle(preferences: SharedPreferences, context: Context): WenkuReadingStyle {
    val values = preferences.all
    val night = WenkuNight.entries.firstOrNull { it.name == values[WENKU_STYLE_PREFIX + "night"] } ?: WenkuNight.FOLLOW
    val dark = if (night == WenkuNight.FOLLOW) {
        val system = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        night.resolve(mihonNightMode(context), system)
    } else {
        night.resolve(null, false)
    }
    return WenkuReadingStyle.fromPreferences(values, dark)
}

private fun mihonNightMode(context: Context): Boolean? {
    val saved = context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)
        .all["pref_theme_mode_key"]
    when (saved) {
        "DARK" -> return true
        "LIGHT" -> return false
        "SYSTEM" -> return null
    }
    // Mirrors BiliNovel's AppCompat fallback on hosts that don't expose Mihon's theme key.
    val mode = runCatching {
        val delegate = Class.forName("androidx.appcompat.app.AppCompatDelegate")
        runCatching { delegate.getMethod("getDefaultNightMode").invoke(null) as Int }.getOrElse {
            delegate.getDeclaredField("sDefaultNightMode").apply { isAccessible = true }.getInt(null)
        }
    }.getOrNull()
    return when (mode) {
        1 -> false
        2 -> true
        else -> null
    }
}

internal fun wenkuReadingPreferences(screen: PreferenceScreen, preferences: SharedPreferences, refresh: () -> WenkuPageListRefreshResult) {
    val context = screen.context
    val choices = mutableListOf<ReadingPreference>()
    val typography by lazy { wenkuPreferenceGroup(screen, "文字排版") }
    val colors by lazy { wenkuPreferenceGroup(screen, "颜色与主题") }
    val storage by lazy { wenkuPreferenceGroup(screen, "缓存与下载") }

    fun list(
        name: String,
        label: String,
        presets: Map<String, String>,
        default: String,
        add: (Preference) -> Unit,
        numberRange: IntRange? = null,
        unit: String = "",
        color: Boolean = false,
    ) {
        val preferenceKey = WENKU_STYLE_PREFIX + name
        val saved = preferences.all[preferenceKey]
        val stored = saved as? String
        val value = when {
            stored != null && stored in presets -> stored
            numberRange != null -> wenkuInteger(stored, numberRange)?.toString() ?: default
            else -> default
        }
        if (saved != null && saved != value) preferences.edit().putString(preferenceKey, value).apply()

        val item = ListPreference(context).apply {
            key = preferenceKey
            title = label
            setDefaultValue(default)
        }

        fun sync(newValue: String) {
            val options = wenkuReadingOptions(presets, newValue, numberRange != null, color, unit)
            item.entryValues = options.keys.toTypedArray()
            item.entries = options.values.toTypedArray()
            val style = if (color) wenkuReadingStyle(preferences, context) else null
            val custom = when (name) {
                "paper" -> style?.customPaper
                "ink" -> style?.customInk
                else -> null
            }
            val summary = if (custom != null && style != null) {
                val effective = if (name == "paper") style.backgroundColor else style.textColor
                "#${custom.hexRgb()} · ${if (style.dark) "深色" else "浅色"}" +
                    if (custom != effective) "（当前文字显示为 #${effective.hexRgb()}）" else ""
            } else {
                options[newValue]
            }
            item.summary = wenkuLiteralListSummary(summary)
        }

        val reset = {
            if (color) {
                preferences.edit()
                    .remove(wenkuColorPreferenceKey(name, dark = false))
                    .remove(wenkuColorPreferenceKey(name, dark = true)).apply()
            }
            item.value = default
            sync(default)
        }
        choices += ReadingPreference(reset) { sync(item.value ?: default) }
        item.setOnPreferenceChangeListener { _, newValue ->
            val selected = newValue as? String ?: return@setOnPreferenceChangeListener false
            when {
                numberRange != null && (selected == CUSTOM_ENTRY || selected !in presets) -> {
                    inputValue(
                        context,
                        label,
                        item.value ?: default,
                        "输入 ${numberRange.first}–${numberRange.last} 的整数$unit。" +
                            if (name == "paragraph_gap") " 0 保留网页空行。" else "",
                        InputType.TYPE_CLASS_NUMBER,
                    ) { raw ->
                        val parsed = wenkuInteger(raw, numberRange)?.toString()
                            ?: return@inputValue "请输入 ${numberRange.first}–${numberRange.last} 的整数"
                        item.value = parsed
                        sync(parsed)
                        null
                    }
                    false
                }
                selected == CUSTOM_ENTRY && color -> {
                    val style = wenkuReadingStyle(preferences, context)
                    val current = if (name == "paper") style.backgroundColor else style.textColor
                    inputValue(
                        context,
                        "$label · ${if (style.dark) "深色" else "浅色"}",
                        "#${current.hexRgb()}",
                        "输入 #RRGGBB，例如 #FAFAF8。自定义颜色仅用于当前的浅色或深色主题。",
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                    ) { raw ->
                        val parsed = wenkuHexColor(raw) ?: return@inputValue "请输入 6 位十六进制颜色，例如 #FAFAF8"
                        if (name == "ink" && wenkuColorContrast(parsed.toRgb(), style.backgroundColor) < WENKU_MIN_CONTRAST) {
                            return@inputValue "文字与背景的对比度太低，请选择更浅或更深的颜色"
                        }
                        preferences.edit().putString(wenkuColorPreferenceKey(name, style.dark), parsed).apply()
                        choices.forEach { it.sync() }
                        null
                    }
                    false
                }
                selected in presets -> {
                    if (color) {
                        val dark = wenkuReadingStyle(preferences, context).dark
                        preferences.edit().remove(wenkuColorPreferenceKey(name, dark)).apply()
                    }
                    item.value = selected
                    choices.forEach { it.sync() }
                    false
                }
                else -> false
            }
        }
        add(item)
        sync(value)
    }

    fun numbers(name: String, label: String, presets: List<Int>, default: Int, range: IntRange, unit: String, labels: List<String> = presets.map { "$it$unit" }) = list(name, label, presets.map(Int::toString).zip(labels).toMap(), default.toString(), typography, range, unit)

    val defaults = WenkuReadingStyle()
    numbers("body_size", "正文字号", WenkuReadingStyle.BODY_SIZES, defaults.bodySize, WenkuReadingStyle.BODY_RANGE, " px", wenkuFontSizeLabels(WenkuReadingStyle.BODY_SIZES))
    numbers("heading_size", "标题字号", WenkuReadingStyle.HEADING_SIZES, defaults.headingSize, WenkuReadingStyle.HEADING_RANGE, " px", wenkuFontSizeLabels(WenkuReadingStyle.HEADING_SIZES))
    numbers("line_spacing", "行距", WenkuReadingStyle.LINE_SPACING, defaults.lineSpacingPercent, WenkuReadingStyle.LINE_RANGE, "%", listOf("紧凑 · 115%", "标准 · 135%", "宽松 · 155%", "很宽松 · 175%"))
    numbers("paragraph_gap", "段落间距", WenkuReadingStyle.PARAGRAPH_GAPS, defaults.paragraphGap, WenkuReadingStyle.PARAGRAPH_RANGE, " px", listOf("紧凑 · 18 px", "标准（保留原空行）", "宽松 · 72 px"))
    numbers("side_margin", "左右页边距", WenkuReadingStyle.SIDE_MARGINS, defaults.horizontalMargin, WenkuReadingStyle.MARGIN_RANGE, " px")
    list("paper", "背景颜色", WenkuPaper.entries.associate { it.name to it.label }, defaults.paper.name, colors, color = true)
    list("ink", "正文颜色", WenkuInk.entries.associate { it.name to it.label }, defaults.ink.name, colors, color = true)
    list("night", "深色模式", WenkuNight.entries.associate { it.name to it.label }, WenkuNight.FOLLOW.name, colors)
    storage(
        plainPreference(context).apply {
            title = "应用到已读章节"
            summary = "退出阅读器后，点此重新分页，再打开章节。切换 Mihon 主题后也可点此更新。"
            setOnPreferenceClickListener {
                setEnabled(false)
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        val result = withContext(Dispatchers.IO) { refresh() }
                        val message = when {
                            result.incompatible -> "当前 Mihon 的页列表无法刷新，新章节将使用所选样式"
                            result.failed > 0 -> "已刷新 ${result.updated} 个章节，还有 ${result.failed} 个待刷新，请退出阅读器再试"
                            result.updated > 0 -> "已刷新 ${result.updated} 个章节，返回阅读器即可查看"
                            else -> "已保存样式，打开章节即可"
                        }
                        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    } finally {
                        setEnabled(true)
                    }
                }
                true
            }
        },
    )
    storage(
        plainPreference(context).apply {
            title = "恢复默认阅读样式"
            summary = "恢复字号、间距、颜色和深色模式。再点「应用到已读章节」可重排已读页。"
            setOnPreferenceClickListener {
                choices.forEach { it.reset() }
                choices.forEach { it.sync() }
                true
            }
        },
    )
    storage(
        plainPreference(context).apply {
            title = "离线下载"
            summary = "使用 Mihon 章节下载。下载期间请保持样式一致；已下载页面保留下载时的样式。"
            setEnabled(false)
        },
    )
}

private const val CUSTOM_ENTRY = "custom"
private data class ReadingPreference(val reset: () -> Unit, val sync: () -> Unit)

internal fun wenkuFontSizeLabels(sizes: List<Int>): List<String> = listOf("小号", "标准", "大号").zip(sizes) { label, size -> "$label · $size px" }

internal fun wenkuRemoveLegacyWebViewPreference(preferences: SharedPreferences) {
    val key = "wenku8_webview_entry"
    if (preferences.contains(key)) preferences.edit().remove(key).apply()
}

internal fun wenkuWebsitePreferences(
    screen: PreferenceScreen,
    preferences: SharedPreferences,
    recovery: WenkuWebViewRecovery,
    entry: WenkuEntry,
    select: (WenkuEntry) -> Unit,
    browse: WenkuBrowse,
) {
    val add = wenkuPreferenceGroup(screen, "网站访问")
    val context = screen.context
    add(
        ListPreference(context).apply {
            key = ENTRY_KEY
            title = "站点入口"
            entries = ENTRY_HOSTS.mapIndexed { index, host -> if (index == 0) "$host（主站）" else host }.toTypedArray()
            entryValues = ENTRY_HOSTS.toTypedArray()
            setDefaultValue(ENTRY_HOSTS.first())
            summary = entry.preferred
            setOnPreferenceChangeListener { _, value ->
                val chosen = WenkuEntry(value as? String)
                preferences.edit().putString(ENTRY_KEY, chosen.preferred).apply()
                select(chosen)
                summary = chosen.preferred
                true
            }
        },
    )
    fun status(): String {
        val seen = preferences.getLong(ACCOUNT_KEY, 0)
        if (seen == 0L) return "尚未确认登录状态"
        val time = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            .format(java.util.Date(kotlin.math.abs(seen)))
        return (if (seen > 0) "上次确认已登录" else "上次访问需要登录") + " · $time"
    }
    val account = plainPreference(context).apply {
        title = "文库账号"
        summary = status() + "。点击登录或刷新"
    }
    fun refreshProfile() {
        account.setEnabled(false)
        account.summary = "正在获取账号信息…"
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val name = withTimeoutOrNull(35_000) { withContext(Dispatchers.IO) { browse.profile() } }
                account.summary = if (name != null) "已登录 · $name" else status() + "。本次未能确认账号"
            } catch (error: WenkuAccessException) {
                account.summary = status() + "。" + error.message
            } finally {
                account.setEnabled(true)
            }
        }
    }
    account.setOnPreferenceClickListener {
        val loginSelected = recovery.loginSelected()
        val instructions = if (loginSelected) {
            "WebView 已指定登录页。取消指定不会退出账号。"
        } else {
            "正常阅读无需操作。需要重新登录时，可将 WebView 临时设为原站登录页。"
        }
        AlertDialog.Builder(context)
            .setTitle("文库账号")
            .setMessage(status() + "\n\n$instructions\n\n$WENKU_WEBVIEW_ACTION")
            .setPositiveButton("刷新资料") { _, _ -> refreshProfile() }
            .setNeutralButton(if (loginSelected) "取消指定" else "指定登录页") { _, _ ->
                recovery.setLoginSelected(!loginSelected)
                account.summary = if (!loginSelected) {
                    "已选择 HTTPS 登录页。$WENKU_WEBVIEW_ACTION"
                } else {
                    status() + "。WebView 将自动打开待验证页面或首页"
                }
            }
            .setNegativeButton("取消", null)
            .show()
        true
    }
    add(account)
    val manage = wenkuShelfPreference(context, browse)
    manage.setVisible(preferences.getBoolean(SHELF_WRITE_KEY, false))
    add(
        SwitchPreferenceCompat(context).apply {
            key = SHELF_WRITE_KEY
            title = "允许修改云书架"
            summary = "开启后可手动增删原站收藏，每次操作需确认。关闭时仅可查看。"
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, value ->
                val enabled = value as? Boolean ?: return@setOnPreferenceChangeListener false
                preferences.edit().putBoolean(SHELF_WRITE_KEY, enabled).apply()
                manage.setVisible(enabled)
                true
            }
        },
    )
    add(manage)
    add(
        plainPreference(context).apply {
            title = "更新作品标签"
            summary = "从文库读取标签，重新进入来源后生效"
            setOnPreferenceClickListener {
                setEnabled(false)
                summary = "正在读取标签…"
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        val count = withTimeoutOrNull(35_000) { withContext(Dispatchers.IO) { browse.refreshTags() } }
                        summary = if (count == null) "请求超时，已保留原列表" else "已读取 $count 个标签，重新进入来源后生效"
                    } catch (error: WenkuAccessException) {
                        summary = error.message
                    } finally {
                        setEnabled(true)
                    }
                }
                true
            }
        },
    )
}

private fun wenkuShelfPreference(context: Context, browse: WenkuBrowse): Preference = plainPreference(context).apply {
    title = "管理云书架"
    val hint = "手动添加或移除原站收藏，不影响本地书库"
    summary = hint

    fun <T : Any> runTask(writing: Boolean, work: suspend () -> T, done: (T) -> Unit) {
        setEnabled(false)
        summary = if (writing) "正在提交并核对云书架…" else "正在加载…"
        CoroutineScope(Dispatchers.Main).launch {
            val result = try {
                withTimeoutOrNull(90_000) { withContext(Dispatchers.IO) { work() } }
            } catch (error: WenkuAccessException) {
                summary = error.message + if (writing) "。请先刷新书架核对，再决定是否重试。" else ""
                return@launch
            } catch (_: java.io.IOException) {
                summary = "网络连接中断，请刷新书架核对结果"
                return@launch
            } finally {
                setEnabled(true)
            }
            if (result == null) {
                summary = "请求超时，请刷新书架核对结果"
                return@launch
            }
            summary = hint
            if (!isAttachedToWindow(context)) return@launch
            done(result)
        }
    }

    fun confirm(item: ShelfItem, remove: Boolean, name: String) {
        val action = if (remove) "从云书架移除" else "加入云书架"
        AlertDialog.Builder(context)
            .setTitle(action)
            .setMessage("账号 $name\n《${item.book.title}》\n${item.book.path}\n\n只修改原站收藏，本地书库不变。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认$action") { _, _ ->
                runTask(true, { browse.changeShelf(item, remove, name) }) { message ->
                    summary = message + " · " + item.book.title
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    fun choose(keyword: String?, page: Int = 1) {
        val remove = keyword == null
        runTask(false, {
            val name = browse.profile() ?: throw WenkuAccessException(AccessFailure.STRUCTURE, "未确认当前账号，请先刷新账号资料")
            val results = keyword?.let { browse.search(page, it) }
            val items = results?.books?.map { ShelfItem(it, null) } ?: browse.shelfItems()
            Triple(name, items, results?.hasNextPage == true)
        }) { (name, items, next) ->
            if (items.isEmpty()) {
                summary = if (remove) "默认分组中没有可移除的书" else "没有找到相关书籍"
                return@runTask
            }
            AlertDialog.Builder(context)
                .setTitle(if (remove) "选择要移除的书 · $name" else "选择要添加的书 · $name")
                .setItems(items.map { it.book.title }.toTypedArray()) { _, index -> confirm(items[index], remove, name) }
                .setNegativeButton("取消", null)
                .apply { if (next) setPositiveButton("下一页") { _, _ -> choose(keyword, page + 1) } }
                .show()
        }
    }

    setOnPreferenceClickListener {
        AlertDialog.Builder(context)
            .setTitle("管理云书架")
            .setMessage("仅修改原站默认分组，本地书库不变。")
            .setNeutralButton("移除收藏") { _, _ -> choose(null) }
            .setNegativeButton("取消", null)
            .setPositiveButton("添加收藏") { _, _ ->
                inputValue(context, "添加收藏", "", "输入书名搜索", InputType.TYPE_CLASS_TEXT, "搜索") { raw ->
                    if (raw.isBlank()) return@inputValue "请输入书名"
                    choose(raw.trim())
                    null
                }
            }
            .show()
        true
    }
}

private fun isAttachedToWindow(context: Context): Boolean {
    var current = context
    while (current is android.content.ContextWrapper) {
        if (current is android.app.Activity) return !current.isDestroyed && !current.isFinishing
        current = current.baseContext
    }
    return true
}

internal fun wenkuWebsiteMessage(failure: AccessFailure?, hasPending: Boolean = false): String = when (failure) {
    null -> if (hasPending) "热门榜可访问。来源 WebView 仍保留待处理的入口。" else "热门榜可访问。"
    AccessFailure.OFFLINE -> "设备未连接网络。恢复联网后再检查。"
    AccessFailure.NETWORK -> "连接网站失败。请检查网络、DNS 或代理，然后重试。"
    AccessFailure.LOGIN_REQUIRED, AccessFailure.SESSION_EXPIRED -> "热门榜要求登录。$WENKU_WEBVIEW_ACTION，按页面提示操作。请使用 HTTPS 登录页。"
    AccessFailure.CHALLENGE -> "热门榜请求需要安全验证。$WENKU_WEBVIEW_ACTION，保留现有账号登录。若网页可访问，返回原页面重试。"
    AccessFailure.RATE_LIMITED -> "网站访问频繁，正在限流。请稍后手动重试。"
    AccessFailure.CLOUDFLARE_BLOCK -> "Cloudflare 拒绝插件的请求。可在来源 WebView 确认网页是否可访问。"
    AccessFailure.FORBIDDEN -> "网站拒绝访问（403）。可在来源 WebView 确认网页是否可访问。"
    AccessFailure.HTTP -> "网站返回错误响应，请稍后重试。"
    AccessFailure.STRUCTURE -> "网站有响应，但插件未识别到热门榜。可在来源 WebView 查看。"
}

internal fun wenkuReadingOptions(presets: Map<String, String>, value: String, numeric: Boolean, color: Boolean, unit: String): Map<String, String> = presets.toMutableMap().apply {
    when {
        numeric && value !in presets -> put(value, "自定义 · $value$unit")
        numeric || color -> put(CUSTOM_ENTRY, "自定义…")
    }
}

// ListPreference passes the summary to String.format when binding the row.
internal fun wenkuLiteralListSummary(text: String?): String? = text?.replace("%", "%%")

private fun inputValue(context: Context, title: String, initial: String, hint: String, type: Int, button: String = "保存", save: (String) -> String?) {
    val inset = (24 * context.resources.displayMetrics.density).toInt()
    val edit = EditText(context).apply {
        inputType = type
        isSingleLine = true
        setText(initial)
        selectAll()
    }
    val container = FrameLayout(context).apply {
        setPadding(inset, 0, inset, 0)
        addView(edit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    val dialog = AlertDialog.Builder(context)
        .setTitle(title)
        .setMessage(hint)
        .setView(container)
        .setNegativeButton("取消", null)
        .setPositiveButton(button, null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val error = save(edit.text.toString())
            if (error == null) dialog.dismiss() else edit.error = error
        }
    }
    edit.requestFocus()
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    dialog.show()
}

/** PreferenceCategory is available in the host, but absent from the tachiyomix compile stub. */
internal fun wenkuPreferenceGroup(screen: PreferenceScreen, title: String): (Preference) -> Unit {
    val category = runCatching {
        val type = Class.forName("androidx.preference.PreferenceCategory").asSubclass(Preference::class.java)
        val item = type.getConstructor(Context::class.java).newInstance(screen.context)
        val add = type.getMethod("addPreference", Preference::class.java)
        item.title = title
        item to add
    }.getOrNull()
    if (category != null && screen.addPreference(category.first)) {
        return { preference -> category.second.invoke(category.first, preference) }
    }
    screen.addPreference(
        plainPreference(screen.context).apply {
            this.title = title
            setEnabled(false)
        },
    )
    return { screen.addPreference(it) }
}

// tachiyomix's compile stub omits the real AndroidX constructor.
private fun plainPreference(context: Context): Preference = Preference::class.java.getConstructor(Context::class.java).newInstance(context)
