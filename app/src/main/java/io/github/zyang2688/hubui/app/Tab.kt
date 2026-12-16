package io.github.zyang2688.hubui.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Message
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.security.MessageDigest

/** 一个打开的网页。恢复出来的标签等切过去才真正建 WebView。 */
/** start：一开始打开的网址；设成默认网页时用它，不用网站自己跳到的某一页。 */
class Tab(private val activity: MainActivity, val id: Int, var url: String, var title: String, val start: String = url) {
    private val app = activity.application as HubApp
    var view: WebView? = null
        private set
    var progress = 100
    /** 打不开时的说明；null 表示正常。 */
    var failure: String? = null
        private set
    private var failedAt = 0L
    private val acceptedHosts = mutableSetOf<String>()

    /** 网页最上面一条的颜色，状态栏跟着它，看起来是一整块。 */
    var tint: Int? = null
    /** 已经有画面了。 */
    var drawn = false
        private set

    val host get() = Uri.parse(url).host ?: url
    val label get() = title.ifBlank { host }

    fun ensureView(load: Boolean): WebView = view ?: create().also {
        view = it
        if (load) it.loadUrl(url)
    }

    fun reload() {
        failure = null
        failedAt = 0
        val current = view
        when {
            current == null -> ensureView(true)
            current.url.isNullOrEmpty() || current.url == "about:blank" -> current.loadUrl(url)
            else -> current.reload()
        }
        activity.tabChanged(this)
    }

    fun destroy() {
        view?.let {
            (it.parent as? android.view.ViewGroup)?.removeView(it)
            it.stopLoading()
            it.destroy()
        }
        view = null
        drawn = false
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(): WebView = WebView(activity).apply {
        setBackgroundColor(activity.getColor(R.color.bg)) // 网页画出来之前别是一片黑或白
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.setSupportMultipleWindows(true)
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.mediaPlaybackRequiresUserGesture = true
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(this, Downloads.BLOB_SCRIPT, setOf("*"))
        }
        webViewClient = Client()
        webChromeClient = Chrome()
        setDownloadListener { url, agent, disposition, mime, _ ->
            val target = Uri.parse(url)
            activity.downloads.start(this, url, agent, disposition, mime, "${target.host}:${target.port}" in acceptedHosts)
            if (!drawn) activity.closeTab(this@Tab.id) // 只为下载开的标签，里面没有网页
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val scheme = request.url.scheme?.lowercase()
            if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "blob" || scheme == "data") return false
            if (request.hasGesture() && scheme in setOf("mailto", "tel", "sms", "geo")) activity.openExternal(request.url.toString())
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            // 出错时 WebView 先报错，再通知出错的那一页“开始了”（有时不止一次）：不能因此把说明清掉
            if (System.currentTimeMillis() - failedAt > 2000) failure = null
            remember(url)
        }

        override fun onPageCommitVisible(view: WebView, url: String) {
            view.setBackgroundColor(android.graphics.Color.WHITE) // 没写底色的网页照常是白底
            drawn = true
            activity.tabChanged(this@Tab)
        }

        override fun onPageFinished(view: WebView, url: String) {
            remember(url)
            activity.pageDrawn(this@Tab)
        }
        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) = remember(url)

        private fun remember(next: String) {
            if (next.startsWith("http://") || next.startsWith("https://")) url = next
            activity.tabChanged(this@Tab)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            val text = error.description.toString()
            fail(
                request.url.toString(),
                when {
                    error.errorCode == ERROR_TIMEOUT -> "连接超时"
                    "TUNNEL_CONNECTION" in text || "CONNECTION_REFUSED" in text -> "机器连不上，或者这个服务没在运行"
                    "NAME_NOT_RESOLVED" in text -> "找不到这个网址"
                    else -> text
                },
            )
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            // 本机代理连不上对方时返回的 502，和网站自己的 502 用这个头区分
            if (!request.isForMainFrame) return
            val kind = response.responseHeaders?.entries?.find { it.key.equals("X-Hub-Proxy-Error", true) }?.value ?: return
            fail(
                request.url.toString(),
                when (kind) {
                    "offline" -> "还没有连上 tailnet，连上后会自动重试"
                    "unknown" -> "tailnet 里没有这台机器"
                    "refused" -> "机器在线，但这个服务没在运行"
                    else -> "对方没有响应，机器可能关机或睡眠了"
                },
            )
        }

        private fun fail(address: String, reason: String) {
            url = address
            failedAt = System.currentTimeMillis()
            failure = if (app.offline) "手机没有网络，恢复后会自动重试" else reason
            activity.tabChanged(this@Tab)
        }

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String?) {
            // 127.0.0.1 只可能是我们自己的代理：HubApp 去掉了“本机地址不走代理”的规则，
            // 网页访问 127.0.0.1 也是先到代理、被代理拒绝，所以密码不会给到别人。
            if (host == "127.0.0.1" || host.startsWith("127.0.0.1:")) {
                handler.proceed(app.node.proxyUser(), app.node.proxyPassword())
            } else {
                activity.askPassword(host, realm) { user, password -> if (user == null) handler.cancel() else handler.proceed(user, password) }
            }
        }

        // 自签名证书：只对 tailnet 里的机器问一次（流量本来就有 WireGuard 加密），记住这张证书；换了证书会再问。
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val target = Uri.parse(error.url)
            val site = "${target.host}:${target.port}"
            val print = fingerprint(error)
            val saved = app.prefs.getString("cert $site", null)
            Thread {
                val tailnet = print != null && target.host?.let { app.node.isTailnet(it) } == true
                activity.runOnUiThread {
                    when {
                        !tailnet -> { handler.cancel(); fail(error.url, "网站的安全证书有问题，已经拦下") }
                        saved == print -> { acceptedHosts += site; handler.proceed() }
                        else -> activity.askCertificate(site, print!!, saved != null) { ok ->
                            if (ok) {
                                app.prefs.edit().putString("cert $site", print).apply()
                                acceptedHosts += site
                                handler.proceed()
                            } else {
                                handler.cancel()
                                fail(error.url, "没有信任这个网站的证书")
                            }
                        }
                    }
                }
            }.start()
        }

        private fun fingerprint(error: SslError): String? = error.certificate.x509Certificate?.let { cert ->
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02X".format(it) }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            destroy() // 这个 WebView 已经不能用了；切到它（或正在看）时重新打开同一个网址
            activity.tabCrashed(this@Tab)
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView, value: Int) {
            progress = value
            activity.tabChanged(this@Tab)
        }

        override fun onReceivedTitle(view: WebView, text: String?) {
            title = text?.takeUnless { it.startsWith("http://") || it.startsWith("https://") } ?: ""
            activity.tabChanged(this@Tab)
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, result: Message): Boolean {
            if (!isUserGesture) return false
            val child = activity.newTab("about:blank").ensureView(false)
            (result.obj as WebView.WebViewTransport).webView = child
            result.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) = activity.closeTab(id)

        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams) =
            activity.chooseFiles(callback, params)

        override fun onShowCustomView(view: android.view.View, callback: CustomViewCallback) = activity.enterFullscreen(view, callback)
        override fun onHideCustomView() = activity.exitFullscreen()
    }
}
