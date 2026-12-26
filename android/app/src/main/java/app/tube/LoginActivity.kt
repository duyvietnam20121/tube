package app.tube

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity

/** Signs in on Google's own page and keeps only the resulting YouTube cookies. */
class LoginActivity : ComponentActivity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            fitsSystemWindows = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (Uri.parse(url).host?.endsWith("youtube.com") != true) return
                    val cookie = CookieManager.getInstance().getCookie("https://www.youtube.com")
                    if (cookie?.contains("SAPISID=") == true) {
                        (application as TubeApp).signIn(cookie)
                        finish()
                    }
                }
            }
        }
        setContentView(web)
        web.loadUrl(
            "https://accounts.google.com/ServiceLogin?service=youtube" +
                "&continue=https%3A%2F%2Fm.youtube.com%2F",
        )
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
