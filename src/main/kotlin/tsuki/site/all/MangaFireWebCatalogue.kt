package tsuki.site.all

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import org.json.JSONTokener
import tsuki.MangaLoaderContext
import kotlin.coroutines.resume

/** Render the regular public catalogue. No API calls, JS bridges or cookie extraction. */
internal object MangaFireWebCatalogue {
    private val gate = Mutex()

    // Usagi's @Keep MangaLoaderContextImpl supplies the Android application context.
    // Tsuki's evaluateJs() operates on an empty document, not a loaded web page.
    private fun applicationContext(loader: MangaLoaderContext): Context? {
        if (loader.javaClass.name != "org.draken.usagi.core.parser.MangaLoaderContextImpl") return null
        val field = loader.javaClass.getDeclaredField("androidContext")
        field.isAccessible = true
        return (field.get(loader) as? Context)?.applicationContext
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun load(loader: MangaLoaderContext, url: HttpUrl, page: Int): List<MangaFireBrowse.Row>? {
        require(url.isHttps && url.host == "mangafire.to" && url.port == 443 && url.encodedPath == "/browse")
        val app = applicationContext(loader) ?: return null
        return gate.withLock {
            withTimeoutOrNull(15_000L) {
                withContext(Dispatchers.Main.immediate) {
                    val view = WebView(app)
                    try {
                        view.settings.apply {
                            allowFileAccess = false
                            allowContentAccess = false
                            javaScriptCanOpenWindowsAutomatically = false
                            blockNetworkImage = true
                            domStorageEnabled = true
                            javaScriptEnabled = true
                        }
                        var failed = false
                        view.webViewClient = object : WebViewClient() {
                            override fun onReceivedHttpError(
                                view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse,
                            ) {
                                if (request.isForMainFrame) failed = true
                            }

                            @Deprecated("Required on older Android versions")
                            override fun shouldOverrideUrlLoading(view: WebView, url: String) = true
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                        }
                        view.loadUrl(url.toString())
                        poll(view, page) { failed }
                    } finally {
                        view.stopLoading()
                        view.destroy()
                    }
                }
            }
        }
    }

    private suspend fun poll(view: WebView, page: Int, failed: () -> Boolean): List<MangaFireBrowse.Row>? {
        while (true) {
            delay(250L)
            if (failed()) return null
            val raw = suspendCancellableCoroutine<String?> { continuation ->
                view.evaluateJavascript(RESULTS) { value ->
                    if (continuation.isActive) continuation.resume(value)
                }
            }
            if (raw.isNullOrBlank() || raw == "null") continue
            val html = JSONTokener(raw).nextValue() as? String ?: continue
            return withContext(Dispatchers.Default) { MangaFireBrowse.rows(html, page) }
        }
    }

    private const val RESULTS = """
        (function() {
            if (location.origin !== 'https://mangafire.to' || location.pathname !== '/browse') return null;
            const section = document.querySelector('section.results, section[aria-label="Results"]');
            if (!section || section.querySelector('[aria-busy="true"]')) return null;
            const count = section.querySelector('.results__count strong');
            if (!section.querySelector('a .manga-row__title, a .card__title') &&
                (!count || count.textContent.trim() !== '0')) return null;
            return section.outerHTML;
        })()
    """
}
