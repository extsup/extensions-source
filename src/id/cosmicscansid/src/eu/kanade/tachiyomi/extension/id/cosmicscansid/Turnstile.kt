package eu.kanade.tachiyomi.extension.id.cosmicscansid

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import keiyoushi.utils.toJsonString
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Headless Turnstile solver: fails if Cloudflare asks for a manual tap
@SuppressLint("SetJavaScriptEnabled")
internal fun solveTurnstile(baseUrl: String, siteKey: String, cData: String): String {
    val latch = CountDownLatch(1)
    val handler = Handler(Looper.getMainLooper())
    var webView: WebView? = null
    var result: String? = null

    val bridge = object {
        @JavascriptInterface
        fun post(message: String) {
            result = message
            latch.countDown()
        }
    }

    val html = """
        <!DOCTYPE html>
        <html>
        <head><meta name="viewport" content="width=device-width, initial-scale=1"></head>
        <body>
        <div id="challenge"></div>
        <script>
            function onLoad() {
                turnstile.render('#challenge', {
                    sitekey: ${siteKey.toJsonString()},
                    cData: ${cData.toJsonString()},
                    appearance: 'interaction-only',
                    callback: function (token) { window.bridge.post('token:' + token); },
                    'error-callback': function (code) { window.bridge.post('error:' + code); },
                    'before-interactive-callback': function () { window.bridge.post('error:butuh interaksi'); }
                });
            }
        </script>
        <script src="https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit&amp;onload=onLoad"
                onerror="window.bridge.post('error:script gagal dimuat')"></script>
        </body>
        </html>
    """.trimIndent()

    handler.post {
        try {
            val view = WebView(Injekt.get<Application>())
            webView = view
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.userAgentString = view.settings.userAgentString
                .replace("; wv", "")
                .replace(Regex("""Version/\S+ """), "")
            view.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 1080, 1920)
            view.addJavascriptInterface(bridge, "bridge")
            view.loadDataWithBaseURL("$baseUrl/", html, "text/html", "UTF-8", null)
        } catch (e: Exception) {
            result = "error:${e.message}"
            latch.countDown()
        }
    }

    latch.await(45, TimeUnit.SECONDS)
    handler.post { webView?.destroy() }

    val message = result ?: throw IOException("Turnstile timeout")
    if (!message.startsWith("token:")) {
        throw IOException("Turnstile gagal: ${message.removePrefix("error:")}")
    }
    return message.removePrefix("token:")
}
