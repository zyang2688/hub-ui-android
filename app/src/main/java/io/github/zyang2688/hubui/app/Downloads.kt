package io.github.zyang2688.hubui.app

import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebView
import org.json.JSONObject

/** 下载到手机的“下载/Hub”文件夹。系统的下载管理器不走我们的代理，所以自己下。 */
class Downloads(private val activity: MainActivity) {
    private val app = activity.application as HubApp

    fun start(view: WebView, url: String, userAgent: String?, disposition: String?, mime: String?, insecure: Boolean) {
        if (url.startsWith("blob:")) return blob(view, url, mime)
        if (url.startsWith("data:")) return save(URLUtil.guessFileName(url, disposition, mime), mime) { out -> out.write(decode(url)) }
        if (!URLUtil.isNetworkUrl(url)) return activity.toast("不支持下载这个地址")
        val name = URLUtil.guessFileName(url, disposition, mime)
        val cookie = CookieManager.getInstance().getCookie(url) ?: ""
        val referer = view.url?.takeIf { URLUtil.isNetworkUrl(it) }?.let { it.substringBefore('#').substringBefore('?') } ?: ""
        activity.toast("开始下载 $name")
        Thread {
            finish(name, mime) { uri ->
                val fd = activity.contentResolver.openFileDescriptor(uri, "w")!!.detachFd()
                app.node.download(url, cookie, userAgent ?: "", referer, fd.toLong(), insecure)
            }
        }.start()
    }

    private fun decode(dataUrl: String): ByteArray {
        val (head, body) = dataUrl.split(",", limit = 2)
        return if (head.endsWith(";base64")) Base64.decode(body, Base64.DEFAULT) else java.net.URLDecoder.decode(body.replace("+", "%2B"), "UTF-8").toByteArray()
    }

    private fun save(name: String, mime: String?, write: (java.io.OutputStream) -> Unit) {
        Thread { finish(name, mime) { uri -> activity.contentResolver.openOutputStream(uri)!!.use(write) } }.start()
    }

    private fun finish(name: String, mime: String?, write: (android.net.Uri) -> Unit) {
        val resolver = activity.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            if (!mime.isNullOrEmpty()) put(MediaStore.Downloads.MIME_TYPE, mime.substringBefore(';'))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Hub")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }) ?: return activity.toast("存不了文件")
        try {
            write(uri)
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            activity.toast("已存到 下载/Hub/$name")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            activity.toast("下载失败：${e.message}")
        }
    }

    // blob: 的内容只在网页里，分段取出来。BLOB_SCRIPT 在网页点下载时已经把它留住了。
    private fun blob(view: WebView, url: String, mime: String?) {
        val key = JSONObject.quote(url)
        view.evaluateJavascript("window.__hubBlob ? __hubBlob.read($key) : null", null)
        fun poll(tries: Int) {
            view.evaluateJavascript("window.__hubBlob ? __hubBlob.state($key) : null") { text ->
                val state = text.takeIf { it != "null" }?.let { JSONObject(it) }
                when {
                    state == null || state.has("error") || tries > 300 -> activity.toast("这个文件下载不了")
                    !state.has("length") -> view.postDelayed({ poll(tries + 1) }, 100)
                    else -> {
                        val name = state.optString("name").ifEmpty { URLUtil.guessFileName("http://x/file", null, mime) }.replace('/', '_')
                        pull(view, key, state.getInt("length"), StringBuilder()) { data -> save(name, mime) { it.write(decode(data)) } }
                    }
                }
            }
        }
        poll(0)
    }

    private fun pull(view: WebView, key: String, total: Int, into: StringBuilder, done: (String) -> Unit) {
        if (into.length >= total) {
            view.evaluateJavascript("__hubBlob.drop($key)", null)
            return done(into.toString())
        }
        view.evaluateJavascript("__hubBlob.part($key, ${into.length}, 1048576)") { text ->
            val part = if (text == "null") "" else JSONObject("{\"v\":$text}").getString("v")
            if (part.isEmpty()) activity.toast("这个文件下载不了") else pull(view, key, total, into.append(part), done)
        }
    }

    companion object {
        // 网页常见的写法是 a.href = blobUrl; a.download = 名字; a.click(); 然后马上作废地址，
        // 所以在点的那一下先把内容和名字记下来。
        const val BLOB_SCRIPT = """(function () {
  var blobs = new Map(), kept = new Map(), create = URL.createObjectURL, revoke = URL.revokeObjectURL, click = HTMLAnchorElement.prototype.click;
  URL.createObjectURL = function (value) { var url = create.call(URL, value); if (value instanceof Blob) blobs.set(url, value); return url; };
  URL.revokeObjectURL = function (url) { blobs.delete(url); return revoke.call(URL, url); };
  function keep(a) { if (a && a.hasAttribute('download') && blobs.has(a.href)) { kept.set(a.href, { blob: blobs.get(a.href), name: a.download }); } }
  HTMLAnchorElement.prototype.click = function () { keep(this); return click.call(this); };
  document.addEventListener('click', function (event) { keep(event.target && event.target.closest && event.target.closest('a[download]')); }, true);
  Object.defineProperty(window, '__hubBlob', { value: {
    read: function (url) {
      var item = kept.get(url) || (blobs.has(url) ? { blob: blobs.get(url), name: '' } : null);
      if (!item) return;
      kept.set(url, item);
      var reader = new FileReader();
      reader.onload = function () { item.data = reader.result; };
      reader.onerror = function () { item.error = true; };
      reader.readAsDataURL(item.blob);
    },
    state: function (url) { var item = kept.get(url); return !item || item.error ? { error: true } : item.data ? { length: item.data.length, name: item.name } : {}; },
    part: function (url, from, size) { return kept.get(url).data.substr(from, size); },
    drop: function (url) { kept.delete(url); },
  } });
})();"""
    }
}
