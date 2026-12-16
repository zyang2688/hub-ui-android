package io.github.zyang2688.hubui.app

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 网页占满整个屏幕，上面只有一个小悬浮按钮（标签、菜单、回 Hub 主页都在里面）。 */
class MainActivity : Activity() {
    private val app get() = application as HubApp
    val downloads by lazy { Downloads(this) }

    private lateinit var root: FrameLayout
    private lateinit var bubble: Bubble
    private lateinit var progress: View
    private lateinit var content: FrameLayout
    private lateinit var failureView: LinearLayout
    private lateinit var failureText: TextView
    private lateinit var retry: View
    private var home: HomePage? = null

    private val tabs = mutableListOf<Tab>()
    private var active: Tab? = null // null：在首页
    private var nextId = 1

    /** 给首页看的标签列表；首页的接口在别的线程里读，所以放一份不变的。 */
    @Volatile
    var tabsForHome: List<JSONObject> = emptyList()
        private set

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var photo: Uri? = null
    private var photoFile: File? = null
    private var fullscreen: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var stoppedAt = 0L
    private var started = false
    private val installLater = Runnable { if (!started && fileCallback == null && app.updater.canInstallQuietly) app.updater.install() }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = getColor(id)

    override fun onCreate(state: Bundle?) {
        super.onCreate(null) // 标签自己存（见 save），不用系统的
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.isNavigationBarContrastEnforced = false // 三个按键的导航栏后面不要那层灰
        build()
        setContentView(root)
        paint()
        restore()
        openStartPage()
        app.onStateChange = ::stateChanged
        app.whenProxyReady {
            home = HomePage(this).also { content.addView(it.view, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
            show(active)
        }
        val seen = app.prefs.getInt("version", 0)
        if (seen in 1 until BuildConfig.VERSION_CODE) toast("Hub UI 已更新到 ${BuildConfig.VERSION_NAME}")
        // 换了版本：下一次更新重新试试能不能不打扰你地装
        if (seen != BuildConfig.VERSION_CODE) app.prefs.edit().putInt("version", BuildConfig.VERSION_CODE).remove("update asks").apply()
    }

    override fun onStart() {
        super.onStart()
        started = true
        app.main.removeCallbacks(installLater)
        checkUpdate()
        // 在后台待久了，连接多半已经断了：马上重新找路，不等它自己发现
        if (stoppedAt > 0 && System.currentTimeMillis() - stoppedAt > 15_000) app.refreshNetwork()
        home?.notifyChanged()
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = System.currentTimeMillis()
        started = false
        save()
        // 你离开了 App：趁这时候装新版，不打断你。等两秒，免得只是切出去复制个东西
        app.main.postDelayed(installLater, 2000)
    }

    override fun onDestroy() {
        app.onStateChange = null
        tabs.forEach { it.destroy() }
        home?.view?.destroy()
        super.onDestroy()
    }

    // ---------- 界面 ----------
    private fun build() {
        root = FrameLayout(this)
        progress = View(this).apply { pivotX = 0f }
        failureText = TextView(this).apply { textSize = 15f; gravity = Gravity.CENTER; setLineSpacing(0f, 1.35f) }
        failureView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(36), 0, dp(36), dp(60))
            isClickable = true
            visibility = View.GONE
            addView(failureText)
            retry = pill("重试") { active?.reload() }
            addView(retry, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)).apply { topMargin = dp(20) })
        }
        content = FrameLayout(this).apply { addView(failureView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
        bubble = Bubble(this, app) { panel() }
        root.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(progress, FrameLayout.LayoutParams(MATCH_PARENT, dp(2)))
        root.addView(bubble, FrameLayout.LayoutParams(dp(48), dp(48)))
        content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> bubble.place() }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val box = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            if (fullscreen == null) view.setPadding(box.left, box.top, box.right, box.bottom) else view.setPadding(0, 0, 0, 0)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun barButton(icon: Int, label: String, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = label
        background = null
        setPadding(dp(13), dp(10), dp(13), dp(10))
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setOnClickListener { action() }
    }

    private fun round(fill: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun pill(text: String, action: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = round(color(R.color.accent), 22)
        setPadding(dp(26), 0, dp(26), 0)
        setOnClickListener { action() }
    }

    /** 按现在的深浅色上色；系统切换深浅色时不重建界面（网页会丢），只重新上色。 */
    private fun paint() {
        val bg = color(R.color.bg)
        window.setBackgroundDrawable(ColorDrawable(bg))
        bubble.paint()
        failureView.setBackgroundColor(bg)
        failureText.setTextColor(color(R.color.muted))
        progress.setBackgroundColor(color(R.color.accent))
        tint()
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        setTheme(R.style.Theme_Hub)
        paint()
        active?.let { pageDrawn(it) }
    }

    // ---------- 标签 ----------
    fun newTab(url: String, title: String = "", show: Boolean = true, start: String = url): Tab {
        val tab = Tab(this, nextId++, url, title, start)
        tabs += tab
        if (show) show(tab)
        return tab
    }

    /** 从首页打开：已经开着同一个网站就切过去。 */
    fun openUrl(url: String) {
        val target = Uri.parse(url)
        if (target.scheme != "http" && target.scheme != "https" || target.host.isNullOrEmpty()) return toast("网址不对")
        // 网站首页：切到它开着的标签。带路径的（比如一个下载地址）只有一模一样才算同一个
        val front = (target.path ?: "").trim('/').isEmpty() && target.query == null && target.fragment == null
        show((if (front) tabOf(url) else tabs.find { it.url == url || it.start == url }) ?: newTab(url, show = false))
    }

    private fun tabOf(url: String): Tab? {
        val target = Uri.parse(url)
        return tabs.find { val it = Uri.parse(it.url); it.scheme == target.scheme && it.host == target.host && it.port == target.port }
    }

    // ---------- 打开 App 就进的网页 ----------
    /** 刚启动时：设了默认网页就直接进它，上次看到哪一页也接着（标签是存着的）。 */
    private fun openStartPage() {
        if (!app.node.registered()) return // 先登录
        val url = app.startUrl.ifEmpty { return }
        active = tabOf(url) ?: newTab(url, app.startTitle, show = false)
    }

    private fun isStart(tab: Tab) = app.startUrl.isNotEmpty() && tabOf(app.startUrl) === tab

    fun setStart(url: String, title: String) {
        app.startUrl = url
        app.startTitle = title
        toast(if (url.isEmpty()) "以后打开 App 先到首页" else "以后打开 App 就进“$title”")
        home?.notifyChanged()
    }

    // ---------- 状态栏的颜色、全屏 ----------
    /** 网页画出来了：看看它最上面一条是什么颜色，状态栏跟着。有的网页脚本晚一点才画好，过一会儿再看一次。 */
    fun pageDrawn(tab: Tab) {
        fun look() = tab.view?.evaluateJavascript(TOP_COLOR) { text ->
            val part = text.trim('"').split(',').mapNotNull { it.trim().toIntOrNull() }
            tab.tint = if (part.size == 3) Color.rgb(part[0], part[1], part[2]) else null
            if (tab === active) tint()
        }
        look()
        app.main.postDelayed({ if (tab === active && !isDestroyed) look() }, 1500)
    }

    private fun tint() {
        val color = active?.takeIf { it.failure == null }?.tint ?: color(R.color.bg)
        root.setBackgroundColor(color)
        val light = androidx.core.graphics.ColorUtils.calculateLuminance(color) > 0.4
        WindowInsetsControllerCompat(window, root).apply { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
    }

    private fun applyImmersive() = WindowInsetsControllerCompat(window, root).run {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (app.immersive && active != null) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
    }

    // ---------- 更新 ----------
    private var askedUpdate = ""
    private fun checkUpdate() {
        if (connected) app.updater.check(false)
        if (started && app.updater.needsYou && askedUpdate != app.updater.version) askUpdate()
    }

    /** 系统不让悄悄装时才问。 */
    fun askUpdate() {
        val updater = app.updater
        if (updater.state != "ready" || isFinishing) return
        askedUpdate = updater.version
        val why = if (!updater.allowed) "\n\n第一次要在接下来的系统页面里允许“Hub UI”安装应用，以后就自动更新了。" else ""
        AlertDialog.Builder(this).setTitle("Hub UI ${updater.version} 已经下好")
            .setMessage((if (updater.notes.isEmpty()) "" else updater.notes + "\n\n") + "更新时 App 会自己关掉，再点开就是新版，标签都还在。" + why)
            .setPositiveButton("更新") { _, _ -> installUpdate() }
            .setNegativeButton("以后再说", null).show()
    }

    fun installUpdate() {
        val updater = app.updater
        if (!updater.allowed) {
            @Suppress("DEPRECATION")
            startActivityForResult(updater.permissionIntent(), ALLOW)
            return
        }
        app.prefs.edit().remove("update asks").apply() // 再试一次能不能直接装；不行系统会给确认界面
        updater.install()
        wantsConfirm = true
    }
    private var wantsConfirm = false
    private var connected = false // 上次看到的 tailnet 状态

    fun showTab(id: Int) = tabs.find { it.id == id }?.let { show(it) } ?: Unit

    private fun show(tab: Tab?) {
        if (active !== tab) WindowInsetsControllerCompat(window, root).hide(WindowInsetsCompat.Type.ime())
        active = tab
        if (!app.proxyReady) return // 代理没就绪就打开，流量会绕过 tailnet；就绪后 onCreate 里会再来
        if (tab != null && tab.view?.parent == null) {
            val view = tab.ensureView(tab.url != "about:blank")
            content.addView(view, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        for (item in tabs) item.view?.let {
            it.visibility = if (item === tab) View.VISIBLE else View.GONE
            if (item === tab) it.onResume() else it.onPause()
        }
        tint()
        if (tab != null) pageDrawn(tab)
        home?.view?.visibility = if (tab == null) View.VISIBLE else View.GONE
        (if (tab == null) home?.view else tab.view)?.requestFocus()
        applyImmersive()
        refresh()
        save()
        if (tab == null) home?.notifyChanged()
    }

    private fun refresh() {
        val tab = active
        bubble.visibility = if (tab == null) View.GONE else View.VISIBLE
        val loading = tab != null && tab.failure == null && tab.progress < 100
        progress.visibility = if (tab == null) View.GONE else if (loading) View.VISIBLE else View.INVISIBLE
        progress.scaleX = (tab?.progress ?: 0) / 100f
        val connecting = tab != null && tab.failure == null && !tab.drawn && tab.url != "about:blank" && !connected
        failureView.visibility = if (tab?.failure != null || connecting) View.VISIBLE else View.GONE
        retry.visibility = if (connecting) View.INVISIBLE else View.VISIBLE
        failureText.text = if (connecting) (if (app.offline) "手机没有网络" else "正在连接 tailnet…")
            else tab?.failure?.let { "打不开 ${Uri.parse(tab.url).encodedAuthority ?: tab.host}\n$it" } ?: ""
        tabsForHome = tabs.map { JSONObject().put("id", it.id).put("title", it.label).put("url", it.url) }
    }

    fun tabChanged(tab: Tab) {
        if (tab === active) refresh() else tabsForHome = tabs.map { JSONObject().put("id", it.id).put("title", it.label).put("url", it.url) }
    }

    fun tabCrashed(tab: Tab) {
        if (tab === active) show(tab)
    }

    fun closeTab(id: Int) {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return
        val tab = tabs.removeAt(index)
        tab.destroy()
        if (tab === active) show(tabs.getOrNull(index - 1)) else { refresh(); save(); home?.notifyChanged() }
    }

    fun replaceHome(create: () -> View) {
        home?.view?.let { content.removeView(it); it.destroy() }
        content.addView(create(), 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        show(active)
    }

    private fun save() {
        val list = JSONArray()
        tabs.filter { it.url.startsWith("http") }.forEach { list.put(JSONObject().put("url", it.url).put("title", it.title).put("start", it.start).put("active", it === active)) }
        app.prefs.edit().putString("tabs", list.toString()).apply()
    }

    /** App 被系统杀掉后再打开：标签都还在，正在看的马上加载，其他的切过去再加载。 */
    private fun restore() {
        val list = try { JSONArray(app.prefs.getString("tabs", "[]")) } catch (e: Exception) { JSONArray() }
        for (i in 0 until list.length()) {
            val item = list.getJSONObject(i)
            val tab = newTab(item.getString("url"), item.optString("title"), show = false, start = item.optString("start", item.getString("url")))
            if (item.optBoolean("active")) active = tab
        }
        refresh()
    }

    private fun stateChanged() {
        home?.notifyChanged()
        connected = JSONObject(app.node.status()).optString("state") == "running"
        refresh()
        val confirm = app.updater.confirm
        if (confirm != null && wantsConfirm && started) {
            app.updater.confirm = null
            wantsConfirm = false
            startActivity(confirm)
        } else checkUpdate()
        // 没网、没连上时打开失败的网页，恢复后自动重试
        val tab = active ?: return
        if (tab.failure != null && !app.offline && connected) tab.reload()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val view = active?.view
        when {
            fullscreen != null -> exitFullscreen()
            view != null && active?.failure == null && view.canGoBack() -> view.goBack()
            active?.let { isStart(it) } == true -> moveTaskToBack(true) // 默认网页就是“第一页”
            active != null -> show(null)
            else -> moveTaskToBack(true)
        }
    }

    // ---------- 底部弹层 ----------
    private fun sheet(fill: (LinearLayout, Dialog) -> Unit) {
        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(10))
        }
        val panel = ScrollView(this).apply {
            background = GradientDrawable().apply {
                setColor(color(R.color.card))
                val r = dp(20).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            addView(list)
            isClickable = true
        }
        val frame = FrameLayout(this).apply {
            addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { topMargin = dp(90) })
            setOnClickListener { dialog.dismiss() }
        }
        ViewCompat.setOnApplyWindowInsetsListener(frame) { _, insets ->
            panel.setPadding(0, 0, 0, insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom)
            insets
        }
        fill(list, dialog)
        dialog.setContentView(frame)
        dialog.window?.apply {
            setLayout(MATCH_PARENT, MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(0x80000000.toInt()))
            WindowCompat.setDecorFitsSystemWindows(this, false)
            statusBarColor = Color.TRANSPARENT
            navigationBarColor = Color.TRANSPARENT
            isNavigationBarContrastEnforced = false
        }
        dialog.show()
    }

    private fun sheetRow(title: String, subtitle: String?, strong: Boolean, onClose: (() -> Unit)?, action: () -> Unit) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(8), dp(4), dp(8))
        minimumHeight = dp(52)
        if (strong) background = round(androidx.core.graphics.ColorUtils.setAlphaComponent(color(R.color.accent), 36), 12)
        val text = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = title; textSize = 16f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setTextColor(color(R.color.fg)) })
            if (subtitle != null) addView(TextView(context).apply { text = subtitle; textSize = 12f; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE; setTextColor(color(R.color.muted)) })
        }
        addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (onClose != null) addView(
            barButton(R.drawable.ic_close, "关闭 $title") { onClose() }.apply { drawable.setTint(color(R.color.muted)) },
            LinearLayout.LayoutParams(dp(44), dp(44)),
        )
        setOnClickListener { action() }
    }

    /** 悬浮按钮点开的面板：上面一排常用的，下面是开着的标签。 */
    private fun panel() = sheet { list, dialog ->
        fun tool(icon: Int, label: String, on: Boolean = false, action: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = round(color(R.color.bg), 14)
            val ink = color(if (on) R.color.accent else R.color.fg)
            addView(android.widget.ImageView(context).apply { setImageResource(icon); drawable.mutate().setTint(ink) }, LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(TextView(context).apply { text = label; textSize = 12.5f; gravity = Gravity.CENTER; maxLines = 1; setTextColor(ink); setPadding(0, dp(6), 0, 0) })
            setOnClickListener { dialog.dismiss(); action() }
        }
        fun fill() {
            list.removeAllViews()
            val tab = active ?: return dialog.dismiss()
            val start = isStart(tab)
            val tools = LinearLayout(this)
            listOf(
                tool(R.drawable.ic_hub, "Hub") { show(null) },
                tool(R.drawable.ic_refresh, "刷新") { tab.reload() },
                tool(R.drawable.ic_star, if (start) "默认网页" else "设为默认", start) { if (start) setStart("", "") else setStart(if (tab.start.startsWith("http")) tab.start else tab.url, tab.label) },
                tool(R.drawable.ic_full, if (app.immersive) "退出全屏" else "全屏", app.immersive) { app.immersive = !app.immersive; applyImmersive() },
            ).forEachIndexed { i, item -> tools.addView(item, LinearLayout.LayoutParams(0, dp(68), 1f).apply { if (i > 0) marginStart = dp(8) }) }
            list.addView(tools, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(4), dp(4), dp(4), dp(10)) })
            for (item in tabs) list.addView(
                sheetRow(item.label, Uri.parse(item.url).let { (it.host ?: "") + if (it.port > 0) ":${it.port}" else "" }, item === active, {
                    closeTab(item.id)
                    fill()
                }) { dialog.dismiss(); show(item) },
            )
            if (tab.view?.canGoForward() == true) list.addView(sheetRow("前进", null, false, null) { dialog.dismiss(); tab.view?.goForward() })
            list.addView(sheetRow("复制网址", null, false, null) {
                dialog.dismiss()
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("网址", tab.url))
            })
        }
        fill()
    }

    // ---------- 对话框 ----------
    fun toast(text: String) = runOnUiThread { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }

    fun openExternal(url: String) {
        if (Uri.parse(url).scheme?.lowercase() !in setOf("http", "https", "mailto", "tel", "sms", "geo")) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            toast("没有能打开它的 App")
        }
    }

    fun askCertificate(site: String, print: String, changed: Boolean, answer: (Boolean) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(if (changed) "$site 的证书变了" else "信任 $site 的证书？")
            .setMessage(
                (if (changed) "和上次信任的不是同一张。如果你没有重装或更新过它，先别继续。\n\n" else "它用的是自签名证书。它在你的 tailnet 里，连接本身已经加密。\n\n") +
                    "指纹 " + print.chunked(4).take(8).joinToString(" ") + " …",
            )
            .setPositiveButton("信任") { _, _ -> answer(true) }
            .setNegativeButton("不打开") { _, _ -> answer(false) }
            .setOnCancelListener { answer(false) }
            .show()
    }

    /** 网站自己的用户名密码（HTTP 基本认证）。 */
    fun askPassword(host: String, realm: String?, answer: (String?, String) -> Unit) {
        val user = EditText(this).apply { hint = "用户名"; isSingleLine = true }
        val password = EditText(this).apply { hint = "密码"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0); addView(user); addView(password) }
        AlertDialog.Builder(this).setTitle("登录 $host").setMessage(realm?.takeIf { it.isNotBlank() }).setView(box)
            .setPositiveButton("登录") { _, _ -> answer(user.text.toString(), password.text.toString()) }
            .setNegativeButton("取消") { _, _ -> answer(null, "") }
            .setOnCancelListener { answer(null, "") }
            .show()
    }

    // ---------- 选文件、拍照 ----------
    fun chooseFiles(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
        fileCallback?.onReceiveValue(null)
        fileCallback = callback
        val types = params.acceptTypes.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
        val mimes = types.map { if (it.startsWith(".")) android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.drop(1).lowercase()) ?: "*/*" else it }.distinct()
        val images = mimes.isEmpty() || mimes.any { it == "*/*" || it.startsWith("image/") }
        val camera = if (images) cameraIntent() else null
        val intent = if (params.isCaptureEnabled && camera != null) camera else Intent.createChooser(
            Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mimes.singleOrNull() ?: "*/*"
                if (mimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)
            },
            null,
        ).apply { if (camera != null) putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera)) }
        return try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, PICK)
            true
        } catch (e: ActivityNotFoundException) {
            fileCallback = null
            toast("没有能选文件的 App")
            false
        }
    }

    private fun cameraIntent(): Intent? {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (intent.resolveActivity(packageManager) == null) return null
        val dir = File(cacheDir, "photos").apply { mkdirs() }
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000 }?.forEach { it.delete() }
        val file = File(dir, "photo-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())}.jpg")
        photoFile = file
        photo = FileProvider.getUriForFile(this, "io.github.zyang2688.hubui.photos", file)
        return intent.putExtra(MediaStore.EXTRA_OUTPUT, photo)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == ALLOW && app.updater.allowed) installUpdate()
        if (request != PICK) return
        val picked = mutableListOf<Uri>()
        if (result == RESULT_OK) {
            data?.clipData?.let { clip -> for (i in 0 until clip.itemCount) picked += clip.getItemAt(i).uri }
            if (picked.isEmpty()) data?.data?.let { picked += it }
            if (picked.isEmpty() && (photoFile?.length() ?: 0) > 0) photo?.let { picked += it }
        }
        // 别的 App 只能给我们 content:// 的文件；file:// 可能指向我们自己的私有目录，不要
        val safe = picked.filter { it.scheme == "content" && (it.authority != "io.github.zyang2688.hubui.photos" || it == photo) }
        fileCallback?.onReceiveValue(if (safe.isEmpty()) null else safe.toTypedArray())
        fileCallback = null
    }

    // ---------- 视频全屏 ----------
    fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreen != null) return callback.onCustomViewHidden()
        fullscreen = view
        fullscreenCallback = callback
        view.setBackgroundColor(Color.BLACK)
        (window.decorView as ViewGroup).addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        WindowInsetsControllerCompat(window, view).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun exitFullscreen() {
        val view = fullscreen ?: return
        fullscreen = null
        (window.decorView as ViewGroup).removeView(view)
        applyImmersive()
        fullscreenCallback?.onCustomViewHidden()
        fullscreenCallback = null
        ViewCompat.requestApplyInsets(root)
    }

    companion object {
        private const val PICK = 1
        private const val ALLOW = 2
        private const val TOP_COLOR = "(function(){for(var n=document.elementFromPoint(innerWidth/2,3);n;n=n.parentElement){" +
            "var m=/^rgba?\\((\\d+), (\\d+), (\\d+)(?:, ([\\d.]+))?\\)/.exec(getComputedStyle(n).backgroundColor);" +
            "if(m&&(m[4]===undefined||+m[4]>.9))return m.slice(1,4).join()}return /dark/.test(getComputedStyle(document.documentElement).colorScheme)||!document.body||!document.body.childElementCount?'':'255,255,255'})()"
    }
}
