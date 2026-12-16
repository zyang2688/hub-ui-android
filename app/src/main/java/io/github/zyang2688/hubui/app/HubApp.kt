package io.github.zyang2688.hubui.app

import android.app.Application
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import io.github.zyang2688.hubui.core.Core
import io.github.zyang2688.hubui.core.Node
import io.github.zyang2688.hubui.core.Platform
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface

/** 整个 App 一份：内置的 Tailscale（core/ 里的 Go 代码）、WebView 的代理、网络变化。 */
class HubApp : Application(), Platform {
    lateinit var node: Node
        private set
    lateinit var prefs: SharedPreferences
        private set
    val main = Handler(Looper.getMainLooper())
    val updater by lazy { Updater(this) }

    /** 连接状态变了（主线程调用）。 */
    var onStateChange: (() -> Unit)? = null

    /** 所有 WebView 的流量都已经改走本机代理；在这之前不能打开网页。 */
    var proxyReady = false
        private set
    private val proxyWaiters = mutableListOf<() -> Unit>()

    @Volatile
    private var route = "" // 现在走的网卡（不算 VPN）；空串表示手机没有网络
    @Volatile
    private var network: Network? = null // 手机本来的网络：Wi-Fi 或流量，不是 VPN
    private var moved = false
    private var waiting = false // 等知道走哪个网络再开始连
    val offline get() = route.isEmpty()
    private val networkChanged = Runnable {
        val rebind = moved
        moved = false
        Thread { node.networkChanged(route, rebind) }.start()
    }

    override fun onCreate() {
        super.onCreate()
        android.webkit.WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        prefs = getSharedPreferences("hub", MODE_PRIVATE)
        node = Core.newNode(filesDir.path, this)
        // 去掉“本机地址不走代理”的默认规则：这样 127.0.0.1 也只会到我们的代理（它一律拒绝），
        // 手机上别的 App 没法在本机端口上冒充代理来骗代理密码（见 Tabs 的 onReceivedHttpAuthRequest）。
        val config = ProxyConfig.Builder()
            .addProxyRule("http://127.0.0.1:${node.proxyPort()}")
            .removeImplicitRules()
            .build()
        ProxyController.getInstance().setProxyOverride(config, mainExecutor) {
            proxyReady = true
            proxyWaiters.forEach { it() }
            proxyWaiters.clear()
        }
        watchNetwork()
        // 连接之前要先知道走哪块网卡。晚说的话 Tailscale 会当成换了网，掐断正在登录的连接，白等 10 秒
        waiting = node.registered()
        main.postDelayed({ begin() }, 1000) // 没有网络时等不到通知
    }

    fun whenProxyReady(action: () -> Unit) {
        if (proxyReady) action() else proxyWaiters += action
    }

    /** 控制服务器。空串是 Tailscale 官方的；自己搭了 Headscale 就填它的地址。 */
    var controlUrl: String
        get() = prefs.getString("control", null) ?: ""
        set(value) = prefs.edit().putString("control", value).apply()
    /** 电脑上 Hub UI 的地址，比如 http://my-mac:4320。空串是还没填。 */
    var uiUrl: String
        get() = prefs.getString("ui", null) ?: ""
        set(value) = prefs.edit().putString("ui", value).apply()
    /** 可选：提供网页列表的服务（接口见 docs/page-list.md）。空串是不用。 */
    var hubUrl: String
        get() = prefs.getString("hub", null) ?: ""
        set(value) = prefs.edit().putString("hub", value).apply()
    /** 安装包从哪来：电脑上的 Hub UI（build.sh publish 放进去的）。没填地址就不查。 */
    val updateUrl get() = if (uiUrl.isEmpty()) "" else "$uiUrl/__local/hub-app"

    /** 打开 App 就进的网页；空串是进 Hub 主页。 */
    var startUrl: String
        get() = prefs.getString("start", null) ?: ""
        set(value) = prefs.edit().putString("start", value).apply()
    var startTitle: String
        get() = prefs.getString("start title", null) ?: ""
        set(value) = prefs.edit().putString("start title", value).apply()
    var immersive: Boolean
        get() = prefs.getBoolean("immersive", false)
        set(value) = prefs.edit().putBoolean("immersive", value).apply()
    var deviceName: String
        get() = prefs.getString("name", null)
            ?: (Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "android" } + "-hub")
        set(value) = prefs.edit().putString("name", value).apply()

    /** key 只在第一次登录时用，不保存。 */
    fun connect(key: String) {
        Thread {
            try {
                node.start(controlUrl, key, deviceName)
            } catch (e: Exception) {
                android.util.Log.w("Hub", "start", e)
            }
            onState()
        }.start()
    }

    private fun begin() {
        if (!waiting) return
        waiting = false
        connect("")
    }

    /**
     * 盯着手机本来的网络，不管有没有开 VPN：Tailscale 走它，不进 VPN（见 core/route_android.go）。
     * 安卓 11 及以下没有这个接口，只能看默认网络；开着 VPN 时 Tailscale 就从 VPN 里走。
     */
    private fun watchNetwork() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = update(network, link.interfaceName ?: "")
            override fun onLost(network: Network) {
                if (network == this@HubApp.network) update(null, "")
            }
            private fun update(now: Network?, name: String) {
                if (now != network) moved = true
                network = now
                route = name
                if (waiting) {
                    node.networkChanged(name, false) // 还没开始连，只是先记下
                    begin()
                } else refreshNetwork()
                onState()
            }
        }
        val manager = getSystemService(ConnectivityManager::class.java)
        if (Build.VERSION.SDK_INT >= 31) {
            // NetworkRequest 默认就不含 VPN
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            manager.registerBestMatchingNetworkCallback(request, callback, main)
        } else manager.registerDefaultNetworkCallback(callback, main)
    }

    /** 换网、从后台回来时叫 Tailscale 重新找路；短时间内多次只做一次。 */
    fun refreshNetwork() {
        main.removeCallbacks(networkChanged)
        main.postDelayed(networkChanged, 300)
    }

    // ---------- Platform：Go 那边调用 ----------
    override fun onState() {
        main.post { onStateChange?.invoke() }
    }

    override fun bind(fd: Int) {
        val target = network ?: return
        try {
            ParcelFileDescriptor.fromFd(fd).use { target.bindSocket(it.fileDescriptor) }
        } catch (e: IOException) {
            android.util.Log.w("Hub", "VPN 不让绕过，走 VPN：$e")
        }
    }

    override fun lookup(host: String): String {
        val found = try {
            network?.getAllByName(host)
        } catch (e: IOException) {
            null
        } ?: InetAddress.getAllByName(host)
        return found.joinToString(",") { it.hostAddress!!.substringBefore('%') }
    }

    override fun interfaces(): String {
        val list = JSONArray()
        try {
            for (item in NetworkInterface.getNetworkInterfaces()) {
                val addrs = JSONArray()
                for (a in item.interfaceAddresses) {
                    val ip = a.address?.hostAddress?.substringBefore('%') ?: continue
                    addrs.put("$ip/${a.networkPrefixLength}")
                }
                list.put(
                    JSONObject().put("name", item.name).put("index", item.index).put("mtu", item.mtu)
                        .put("up", item.isUp).put("loopback", item.isLoopback).put("p2p", item.isPointToPoint)
                        .put("multicast", item.supportsMulticast()).put("addrs", addrs),
                )
            }
        } catch (e: Exception) {
            android.util.Log.w("Hub", "interfaces", e)
        }
        return list.toString()
    }
}
