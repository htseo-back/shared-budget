package com.taxioo.sharedbudget

import android.content.res.AssetManager
import android.net.Uri
import android.os.Message
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.IOException

internal fun WebView.configurePage() {
    isSaveEnabled = false
    settings.apply {
        javaScriptEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = false
        // 새 창을 현재 창으로 여는 기본 동작을 막고 onCreateWindow에서 거절한다.
        setSupportMultipleWindows(true)
    }
    webChromeClient = object : WebChromeClient() {
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message) = false
        override fun onConsoleMessage(consoleMessage: ConsoleMessage) = true
    }
    setDownloadListener { _, _, _, _, _ -> }
}

internal fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null)

internal class PanelClient(private val assets: AssetManager, private val ready: () -> Unit) : WebViewClient() {
    private fun local(uri: Uri) = uri.scheme == "https" && uri.encodedAuthority == HOST

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !local(request.url) || request.url.encodedPath !in listOf("/", "/index.html")

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
        val url = request.url
        if (!local(url) || request.method != "GET") return notFound()
        val (file, type) = when (url.encodedPath) {
            "/", "/index.html" -> "index.html" to "text/html"
            "/app.js" -> "app.js" to "application/javascript"
            "/app.css" -> "app.css" to "text/css"
            else -> return notFound()
        }
        return try {
            WebResourceResponse(type, "utf-8", 200, "OK", HEADERS, assets.open(file))
        } catch (_: IOException) { notFound() }
    }

    override fun onPageFinished(view: WebView, url: String) {
        if (local(Uri.parse(url))) ready()
    }

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        const val HOME = "https://$HOST/index.html"
        private val HEADERS = mapOf(
            "Content-Security-Policy" to "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
                "base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
            "Cache-Control" to "no-store",
        )
    }
}
