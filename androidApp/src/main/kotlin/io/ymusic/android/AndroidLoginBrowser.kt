package io.ymusic.android

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.ymusic.ui.LoginWebViewState

private const val MODERN_MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

private const val NEXT_BUTTON_JS = """
(function(){
  var btn = document.querySelector('#identifierNext button, #passwordNext button, #identifierNext, #passwordNext, button[jsname="LgbsSe"], button[type="submit"], input[type="submit"]');
  if (btn) { btn.scrollIntoView({block:'center'}); btn.click(); return; }
  var forms = document.getElementsByTagName('form');
  if (forms && forms.length > 0) { forms[0].submit(); }
})();
"""

private const val CAR_LOGIN_FIX_JS = """
(function(){
  try {
    if (document.body) { document.body.style.paddingBottom = '220px'; }
    var inputs = document.querySelectorAll('input[type="email"], input[type="text"], input[type="password"]');
    for (var i = 0; i < inputs.length; i++) {
      if (inputs[i].dataset.hqWired) continue;
      inputs[i].dataset.hqWired = '1';
      inputs[i].addEventListener('keydown', function(e){
        if (e.key === 'Enter' || e.keyCode === 13) {
          var b = document.querySelector('#identifierNext button, #passwordNext button, #identifierNext, #passwordNext, button[type="submit"]');
          if (b) { e.preventDefault(); b.click(); }
        }
      });
    }
  } catch(e){}
})();
"""

/**
 * The Android sign-in WebView (the shell's [io.ymusic.ui.AppGraph.loginBrowser]). Cookies land in
 * the WebView [CookieManager], which [WebViewCookieJar] wraps for engine HTTP.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun AndroidLoginBrowser(
    url: String,
    userAgent: String?,
    state: LoginWebViewState,
    onPageChanged: () -> Unit,
    modifier: Modifier,
) {
    if (HqGecko.wanted()) {
        GeckoLoginBrowser(url, state, onPageChanged, modifier)
        return
    }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            val cookies = CookieManager.getInstance()
            cookies.setAcceptCookie(true)
            WebView(context).apply {
                isFocusable = true
                isFocusableInTouchMode = true
                cookies.setAcceptThirdPartyCookies(this, true)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                // Hongqi Android 8.1 ships Chrome 61 WebView which Google Sign-In blocks on "Next".
                // Presenting a clean modern mobile Chrome UA + stripping WebView marks fixes "Next".
                settings.userAgentString = userAgent ?: MODERN_MOBILE_UA
                settings.javaScriptCanOpenWindowsAutomatically = true
                settings.setSupportMultipleWindows(false)
                settings.setSupportZoom(true)
                settings.builtInZoomControls = false
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

                    @Suppress("OVERRIDE_DEPRECATION")
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = false

                    override fun onPageStarted(view: WebView, u: String?, favicon: Bitmap?) {
                        state.currentUrl = u
                        state.canGoBack = view.canGoBack()
                        onPageChanged()
                    }

                    override fun onPageFinished(view: WebView, u: String?) {
                        state.currentUrl = u
                        state.canGoBack = view.canGoBack()
                        cookies.flush()
                        runCatching { view.evaluateJavascript(CAR_LOGIN_FIX_JS, null) }
                        onPageChanged()
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView, newProgress: Int) {
                        state.progress = newProgress / 100f
                    }

                    override fun onReceivedTitle(view: WebView, title: String?) {
                        state.title = title
                    }
                }
                state.back = { if (canGoBack()) goBack() }
                state.submitNext = {
                    runCatching { evaluateJavascript(NEXT_BUTTON_JS, null) }
                }
                requestFocusFromTouch()
                loadUrl(url)
            }
        },
    )
}
