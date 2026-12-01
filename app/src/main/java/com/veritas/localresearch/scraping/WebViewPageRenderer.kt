package com.veritas.localresearch.scraping

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Android: unsichtbare WebView als JavaScript-Ausweichweg. */
fun createJsPageRenderer(context: Context, userAgent: String): JsPageRenderer? = WebViewPageRenderer(context, userAgent)

private class WebViewPageRenderer(private val context: Context, private val userAgent: String) : BlockAwareJsPageRenderer {
    private val webViewMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isDestroyed = AtomicBoolean(false)
    private var webView: WebView? = null

    private val blockedExtensions = setOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
        ".woff", ".woff2", ".ttf", ".mp4", ".webm", ".mp3", ".css"
    )

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun ensureWebViewOnMain(): WebView? {
        if (isDestroyed.get()) return null
        webView?.let { return it }
        return WebView(context.applicationContext).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.setGeolocationEnabled(false)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.loadsImagesAutomatically = false
            settings.blockNetworkImage = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.userAgentString = userAgent
            webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.cancel(); return true
                }
                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    result?.cancel(); return true
                }
                override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                    result?.cancel(); return true
                }
                override fun onPermissionRequest(request: PermissionRequest?) {
                    request?.deny()
                }
            }
            webView = this
        }
    }

    override suspend fun loadAndEval(url: String, jsScript: String, timeoutMs: Long): String? =
        loadAndEvalOutcome(url, jsScript, timeoutMs).result

    override suspend fun loadAndEvalOutcome(url: String, jsScript: String, timeoutMs: Long): BrowserLoad {
        // Nur dieser Aufruf: hat die Hauptseite mit 403/429/503 geantwortet (Sperre statt Zeitueberschreitung)?
        var blocked = false
        val result = loadAndEvalNow(url, jsScript, timeoutMs) { blocked = true }
        return BrowserLoad(result, blocked = result == null && blocked)
    }

    private suspend fun loadAndEvalNow(url: String, jsScript: String, timeoutMs: Long, onBlocked: () -> Unit): String? {
        if (isDestroyed.get() || !SsrfGuard.isAllowedPublicUrl(url)) return null
        // Name muss auf oeffentliche Adressen zeigen (die WebView loest selbst auf, ohne SsrfGuard.safeDns)
        if (!withContext(Dispatchers.IO) { SsrfGuard.resolvesToPublic(url) }) return null
        return webViewMutex.withLock {
            if (isDestroyed.get()) return@withLock null
            withContext(Dispatchers.Main) {
                val wv = ensureWebViewOnMain() ?: return@withContext null
                try {
                    // Wartende JS-Auswertung: onRenderProcessGone muss sie sofort beenden (sonst Hang bis zum Timeout)
                    var pendingEval: CancellableContinuation<String?>? = null
                    withTimeoutOrNull(timeoutMs) {
                        val loaded = suspendCancellableCoroutine<Boolean> { cont ->
                            // Erst ab dem Start DIESER Ladung zaehlt onPageFinished: ein spaetes Ende der vorigen Seite
                            // (z. B. nach stopLoading) darf nicht deren DOM der neuen URL zuordnen.
                            var started = false
                            var resumed = false
                            fun finish(ok: Boolean) {
                                if (!resumed && cont.isActive) {
                                    resumed = true
                                    cont.resume(ok)
                                }
                            }

                            wv.webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val target = request?.url?.toString().orEmpty()
                                    if (!SsrfGuard.isAllowedPublicUrl(target)) {
                                        finish(false)
                                        return true
                                    }
                                    return false
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val reqUrl = request?.url?.toString().orEmpty()
                                    // Laeuft im Hintergrund-Thread der WebView: hier darf aufgeloest werden (auch Skript-Abrufe ins Heimnetz)
                                    if (!SsrfGuard.resolvesToPublic(reqUrl)) {
                                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                    }
                                    // Tracker/Assets nur fuer Sub-Ressourcen blockieren, niemals die Hauptseite (z. B. climateanalytics.org)
                                    if (request?.isForMainFrame == false) {
                                        val path = request.url?.path?.lowercase(Locale.ROOT).orEmpty()
                                        val host = request.url?.host?.lowercase(Locale.ROOT).orEmpty()
                                        if (blockedExtensions.any { path.endsWith(it) } ||
                                            host.contains("doubleclick") ||
                                            host.contains("googlesyndication") ||
                                            host.contains("google-analytics") ||
                                            host.contains("googletagmanager")
                                        ) {
                                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                        }
                                    }
                                    return super.shouldInterceptRequest(view, request)
                                }

                                override fun onPageStarted(view: WebView?, startedUrl: String?, favicon: Bitmap?) {
                                    if (startedUrl != null && startedUrl != "about:blank") started = true
                                }

                                override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                                    if (started && finishedUrl != "about:blank") finish(true)
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    if (request?.isForMainFrame == true) finish(false)
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?
                                ) {
                                    val status = errorResponse?.statusCode ?: 200
                                    if (request?.isForMainFrame == true && status >= 400) {
                                        if (status == 403 || status == 429 || status == 503) onBlocked()
                                        finish(false)
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: SslError?
                                ) {
                                    handler?.cancel()
                                    finish(false)
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?
                                ): Boolean {
                                    if (webView === view) {
                                        webView = null
                                    }
                                    runCatching { view?.destroy() }
                                    finish(false)
                                    // Laeuft schon die JS-Auswertung, sofort mit null beenden
                                    pendingEval?.let { if (it.isActive) it.resume(null) }
                                    return true
                                }
                            }

                            cont.invokeOnCancellation {
                                mainHandler.post {
                                    if (webView === wv) runCatching { wv.stopLoading() }
                                }
                            }
                            wv.loadUrl(url)
                        }
                        if (!loaded || isDestroyed.get() || webView !== wv) return@withTimeoutOrNull null
                        delay(300) // Kurzes Zeitfenster fuer leichtes DOM-Rendering
                        // Nach dem Delay erneut pruefen, falls Renderer/destroy inzwischen lief
                        if (isDestroyed.get() || webView !== wv) return@withTimeoutOrNull null
                        suspendCancellableCoroutine<String?> { evalCont ->
                            pendingEval = evalCont
                            wv.evaluateJavascript(jsScript) { result ->
                                if (evalCont.isActive) evalCont.resume(result)
                            }
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        if (webView === wv) runCatching {
                            wv.stopLoading()
                            // Fremde JS-Timer sofort beenden
                            wv.loadUrl("about:blank")
                        }
                    }
                }
            }
        }
    }

    override fun destroy() {
        if (!isDestroyed.compareAndSet(false, true)) return
        mainHandler.post {
            webView?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.destroy()
                }
            }
            webView = null
        }
    }
}
