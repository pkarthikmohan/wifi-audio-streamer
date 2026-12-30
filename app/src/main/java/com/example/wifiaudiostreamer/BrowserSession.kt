package com.example.wifiaudiostreamer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.util.Base64
import android.view.WindowManager
import android.webkit.*
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ArrayBlockingQueue

/** Isolated, bundled PWA. No remote documents or third-party frames get the native bridge. */
class BrowserSession(
    private val activity: Activity,
    private val host: Boolean,
    private val scan: () -> Unit,
    private val finish: () -> Unit
) {
    private val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
    private val web = WebView(activity)
    private val packets = ArrayBlockingQueue<ByteArray>(10)
    @Volatile private var closed = false
    private val origin = "https://appassets.androidplatform.net/"
    private val files = mapOf(
        "index.html" to "text/html", "app.js" to "text/javascript",
        "android.js" to "text/javascript", "vendor.js" to "text/javascript", "style.css" to "text/css",
        "192.png" to "image/png", "512.png" to "image/png"
    )

    fun offer(data: ByteArray, size: Int) {
        if (closed) return
        val copy = data.copyOf(size)
        if (!packets.offer(copy)) {
            packets.poll()
            packets.offer(copy)
        }
    }

    private inner class Bridge {
        @JavascriptInterface fun readAudio(): String {
            if (!host || closed) return ""
            val bytes = java.io.ByteArrayOutputStream(8192)
            repeat(10) { bytes.write(packets.poll() ?: return@repeat) }
            return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        }

        @JavascriptInterface fun scanCode() = activity.runOnUiThread { if (!closed) scan() }
        @JavascriptInterface fun end() = activity.runOnUiThread { if (!closed) finish() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun show() {
        web.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val path = request.url.toString().substringBefore('#').removePrefix(origin)
                val type = files[path]
                if (type == null || !request.url.toString().startsWith(origin)) {
                    return WebResourceResponse("text/plain","UTF-8",403,"Blocked",emptyMap(),ByteArrayInputStream(byteArrayOf()))
                }
                val policy = "default-src 'self'; frame-src 'none'; object-src 'none'; connect-src 'none'; base-uri 'none'"
                return WebResourceResponse(type, "UTF-8", 200, "OK",
                    mapOf("Content-Security-Policy" to policy), activity.assets.open("browser/$path"))
            }
        }
        web.addJavascriptInterface(Bridge(), "WifiNative")
        dialog.setContentView(web)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog.setOnCancelListener { if (!closed) finish() }
        dialog.show()
        web.loadUrl(origin + "index.html#android-" + if (host) "host" else "listen")
    }

    fun scanned(value: String) {
        if (!closed && value.length <= 16000) {
            web.evaluateJavascript("window.receivePairCode(${JSONObject.quote(value)})", null)
        }
    }

    fun close() {
        closed = true
        packets.clear()
        dialog.dismiss()
        web.removeJavascriptInterface("WifiNative")
        (web.parent as? android.view.ViewGroup)?.removeView(web)
        web.destroy()
    }
}
