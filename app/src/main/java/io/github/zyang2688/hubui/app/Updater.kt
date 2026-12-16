package io.github.zyang2688.hubui.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 自动更新。隔几小时问一次电脑上的 Hub UI 有没有新版（build.sh publish 放进去的），有就在后台下好，等你离开 App 时装上，
 * 下次打开就是新版。系统不肯悄悄装（没给“安装未知应用”的权限、有的手机总要确认）时才问你。
 * 安装包的签名由安卓核对：不是同一把密钥签的装不上。
 */
class Updater(private val app: HubApp) {
    @Volatile var state = "idle"; private set // idle | checking | downloading | ready | installing | latest | none | error
    @Volatile var version = ""; private set
    @Volatile var notes = ""; private set
    @Volatile var error = ""; private set
    private var checkedAt = 0L

    /** 系统要你确认时给的界面；打开它才能继续装。 */
    var confirm: Intent? = null
    val file get() = File(app.cacheDir, "update/hub.apk")
    val allowed get() = app.packageManager.canRequestPackageInstalls()
    private val silent get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /** 能不打扰你地装上（离开 App 时）。 */
    val canInstallQuietly get() = state == "ready" && silent && allowed && !app.prefs.getBoolean("update asks", false)
    /** 下好了，但要你点一下。 */
    val needsYou get() = state == "ready" && !canInstallQuietly

    fun check(force: Boolean) {
        if (app.updateUrl.isEmpty()) return
        if (state == "checking" || state == "downloading" || state == "ready" || state == "installing") return
        if (!force && System.currentTimeMillis() - checkedAt < 4 * 3600_000L) return
        checkedAt = System.currentTimeMillis()
        set("checking")
        Thread {
            try {
                val res = app.node.fetch("GET", "${app.updateUrl}/latest.json", "")
                if (res.status == 404L) return@Thread set("none") // 那台电脑上没有发布过安装包
                if (res.status != 200L) throw Exception("更新服务器返回 ${res.status}")
                val info = JSONObject(String(res.body ?: ByteArray(0)))
                if (info.getInt("code") <= BuildConfig.VERSION_CODE) {
                    file.delete()
                    return@Thread set("latest")
                }
                version = info.getString("version")
                notes = info.optString("notes")
                val sha = info.getString("sha256")
                if (!file.exists() || hash(file) != sha) {
                    set("downloading")
                    file.parentFile!!.mkdirs()
                    val part = File(file.path + ".part")
                    val mode = ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY
                    app.node.download("${app.updateUrl}/hub.apk", "", "", "", ParcelFileDescriptor.open(part, mode).detachFd().toLong(), false)
                    if (hash(part) != sha) { part.delete(); throw Exception("下载的安装包不完整") }
                    part.renameTo(file)
                }
                set("ready")
            } catch (e: Exception) {
                android.util.Log.w("Hub", "update", e)
                checkedAt = System.currentTimeMillis() - 4 * 3600_000L + 10 * 60_000L // 多半是那台电脑睡着了，十分钟后可以再试
                error = e.message ?: "连不上更新服务器"
                set("error")
            }
        }.start()
    }

    private fun set(value: String) {
        state = value
        app.onState()
    }

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun permissionIntent() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))

    /** 装上。成功的话系统会结束这个 App；结果见 UpdateReceiver。 */
    fun install() {
        if (state != "ready") return
        set("installing")
        Thread {
            try {
                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(app.packageName)
                    setSize(file.length())
                    if (silent) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("hub.apk", 0, file.length()).use { out ->
                        file.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    // 系统要往里面填结果，所以是可变的；只发给我们自己的接收器
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (silent) PendingIntent.FLAG_MUTABLE else 0
                    session.commit(PendingIntent.getBroadcast(app, id, Intent(app, UpdateReceiver::class.java), flags).intentSender)
                }
            } catch (e: Exception) {
                android.util.Log.w("Hub", "install", e)
                failed(e.message ?: "装不上")
            }
        }.start()
    }

    fun asked(intent: Intent?) {
        confirm = intent
        app.prefs.edit().putBoolean("update asks", true).apply() // 这台手机总要确认：以后不在后台试了，直接问
        set("ready")
    }

    fun failed(message: String) {
        error = message
        app.prefs.edit().putBoolean("update asks", true).apply()
        set("ready")
    }
}

/** 安装的结果。成功时 App 已经被换掉，一般收不到。 */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as HubApp
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                app.updater.asked(intent.getParcelableExtra(Intent.EXTRA_INTENT))
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> app.updater.failed("") // 你点了取消
            else -> app.updater.failed(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "装不上")
        }
    }
}
