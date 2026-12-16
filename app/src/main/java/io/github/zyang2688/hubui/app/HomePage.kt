package io.github.zyang2688.hubui.app

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream

/**
 * 首页：打包在 App 里的 assets/home/index.html。只有这个 WebView 有 Native 接口，
 * 而且它只能显示自己的页面：别的地址一概不加载，所以网站碰不到接口。
 */
class HomePage(private val activity: MainActivity) {
    private val app = activity.application as HubApp
    var view: WebView = create()
        private set

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(): WebView = WebView(activity).apply {
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        overScrollMode = WebView.OVER_SCROLL_NEVER
        addJavascriptInterface(Native(), "Native")
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = serve(request)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                activity.replaceHome { this@HomePage.view = create(); this@HomePage.view }
                return true
            }
        }
        loadUrl("$ORIGIN/")
    }

    private fun serve(request: WebResourceRequest): WebResourceResponse {
        val path = request.url.path ?: "/"
        if (request.url.scheme == "https" && request.url.host == HOST && request.method == "GET") {
            try {
                when {
                    path == "/" -> return reply(200, "text/html", activity.assets.open("home/index.html").readBytes(), CSP)
                    path == "/hub/scan" -> return hub("POST", "/api/scan")
                    path == "/hub/state" -> return hub("GET", "/api/state")
                    path.startsWith("/hub/icons/") -> return hub("GET", path.removePrefix("/hub"))
                }
            } catch (e: Exception) {
                return reply(502, "text/plain", (e.message ?: "读不到").toByteArray())
            }
        }
        return reply(404, "text/plain", ByteArray(0))
    }

    private fun hub(method: String, path: String): WebResourceResponse {
        val res = app.node.fetch(method, app.hubUrl.trimEnd('/') + path, if (method == "POST") "{\"force\":true}" else "")
        return reply(res.status.toInt(), res.type.substringBefore(';').trim().ifEmpty { "application/octet-stream" }, res.body ?: ByteArray(0))
    }

    private fun reply(status: Int, type: String, body: ByteArray, csp: String = "default-src 'none'; style-src 'unsafe-inline'; sandbox") =
        WebResourceResponse(
            type, "utf-8", if (status in 300..399) 502 else status, "Status",
            mapOf("Content-Security-Policy" to csp, "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store"),
            ByteArrayInputStream(body),
        )

    fun notifyChanged() = view.evaluateJavascript("window.onNative && onNative()", null)

    private inner class Native {
        @JavascriptInterface
        fun status(): String = JSONObject(app.node.status())
            .put("registered", app.node.registered())
            .put("control", app.controlUrl).put("hub", app.hubUrl).put("ui", app.uiUrl).put("device", app.deviceName)
            .put("tabs", JSONArray(activity.tabsForHome))
            .put("offline", app.offline)
            .put("start", app.startUrl).put("startTitle", app.startTitle)
            .put("version", BuildConfig.VERSION_NAME)
            .put("update", JSONObject().put("state", app.updater.state).put("version", app.updater.version).put("notes", app.updater.notes).put("error", app.updater.error).put("quiet", app.updater.canInstallQuietly))
            .toString()

        @JavascriptInterface
        fun connect(control: String, key: String, name: String) {
            app.controlUrl = control
            app.deviceName = name
            app.connect(key)
        }

        @JavascriptInterface
        fun setHub(url: String) { app.hubUrl = url }

        @JavascriptInterface
        fun setUi(url: String) { app.uiUrl = url }

        @JavascriptInterface
        fun open(url: String) = activity.runOnUiThread { activity.openUrl(url) }

        @JavascriptInterface
        fun setStart(url: String, title: String) = activity.runOnUiThread { activity.setStart(url, title) }

        @JavascriptInterface
        fun checkUpdate() = app.updater.check(true)

        @JavascriptInterface
        fun installUpdate() = activity.runOnUiThread { activity.installUpdate() }

        @JavascriptInterface
        fun openExternal(url: String) = activity.runOnUiThread { activity.openExternal(url) }

        @JavascriptInterface
        fun switchTab(id: Int) = activity.runOnUiThread { activity.showTab(id) }

        @JavascriptInterface
        fun closeTab(id: Int) = activity.runOnUiThread { activity.closeTab(id) }

        @JavascriptInterface
        fun forget() {
            Thread {
                try { app.node.forget() } catch (e: Exception) { android.util.Log.w("Hub", "forget", e) }
                app.onState()
            }.start()
        }
    }

    companion object {
        const val HOST = "home.hub.invalid" // .invalid 永远不会是真网站
        const val ORIGIN = "https://$HOST"
        const val CSP = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'"
    }
}
