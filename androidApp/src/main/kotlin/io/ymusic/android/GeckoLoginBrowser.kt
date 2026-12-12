package io.ymusic.android

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.ymusic.ui.LoginWebViewState
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Hongqi: Google's sign-in page no longer runs on the car's WebView (Chrome 61: "Next" does nothing).
 * On such a WebView the sign-in page opens in GeckoView (Firefox's engine) instead. A built-in
 * extension (assets hqcookies/) sends the YouTube and Google cookies to the app as they change; they
 * are copied into the WebView cookie store, which is the jar the engine reads, so the rest of the app
 * signs in exactly as after a WebView sign-in.
 */
object HqGecko {
    private const val TAG = "HqGecko"
    private const val EXT_ID = "hqcookies@hongqi"
    private const val EXT_URI = "resource://android/assets/hqcookies/"
    private const val NATIVE_APP = "hqapp"

    @Volatile private var runtime: GeckoRuntime? = null
    @Volatile private var onCookies: (() -> Unit)? = null
    private var extReady = false

    /** Set once real sign-in cookies were copied over in this process. */
    @Volatile var signedIn = false
        private set

    /** Gecko for the sign-in: an arm64 device whose WebView is too old for Google's sign-in page. */
    fun wanted(): Boolean {
        if (Build.SUPPORTED_ABIS.none { it == "arm64-v8a" }) return false
        val major = runCatching {
            WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull()
        }.getOrNull() ?: return true
        return major < MIN_WEBVIEW
    }

    /** Google's sign-in runs on recent engines only; below this the WebView fails silently. */
    private const val MIN_WEBVIEW = 100

    /** Called on the main thread. One runtime per process (Gecko allows no second one). */
    fun runtime(context: Context): GeckoRuntime {
        runtime?.let { return it }
        val app = context.applicationContext
        val rt = GeckoRuntime.create(
            app,
            GeckoRuntimeSettings.Builder()
                .consoleOutput(false)
                .aboutConfigEnabled(false)
                .build(),
        )
        runtime = rt
        rt.webExtensionController.ensureBuiltIn(EXT_URI, EXT_ID).accept(
            { ext ->
                if (ext == null) return@accept
                ext.setMessageDelegate(messageDelegate(app), NATIVE_APP)
                extReady = true
                Log.i(TAG, "cookie extension ready")
            },
            { e -> Log.w(TAG, "cookie extension failed", e) },
        )
        return rt
    }

    /**
     * Gecko holds 100-200 MB for the rest of the process and cannot be started a second time in it once
     * shut down, so after a sign-in the app starts again in a fresh process: the account is already in
     * the cookie store, and Gecko stays unloaded until the next sign-in.
     */
    fun restartApp(context: Context) {
        val app = context.applicationContext
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val pi = PendingIntent.getActivity(app, 7, launch, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        Log.i(TAG, "signed in: restarting without Gecko")
        CookieManager.getInstance().flush()
        Handler(Looper.getMainLooper()).postDelayed({
            (app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                .set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 400, pi)
            Process.killProcess(Process.myPid())
        }, 900)
    }

    /** [listener] runs (on the main thread) each time new sign-in cookies were copied over. */
    fun listen(listener: (() -> Unit)?) {
        onCookies = listener
    }

    private fun messageDelegate(app: Context) = object : WebExtension.MessageDelegate {
        override fun onMessage(nativeApp: String, message: Any, sender: WebExtension.MessageSender): GeckoResult<Any>? {
            runCatching {
                val m = message as? JSONObject ?: return@runCatching
                if (m.optString("type") != "cookies") return@runCatching
                val n = import(m.optJSONArray("cookies") ?: JSONArray())
                if (n > 0) {
                    signedIn = true
                    // the code sign-in's token must not ride along once real cookies are there
                    runCatching { TvCodeSignIn.signOut(app) }
                    onCookies?.invoke()
                }
            }.onFailure { Log.w(TAG, "cookies message failed", it) }
            return null
        }
    }

    /** Copies YouTube / Google cookies into the WebView store. Returns how many were set. */
    private fun import(list: JSONArray): Int {
        val cm = CookieManager.getInstance()
        val httpDate = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
        var n = 0
        var hasSid = false
        for (i in 0 until list.length()) {
            val c = list.optJSONObject(i) ?: continue
            val name = c.optString("name")
            val domain = c.optString("domain")
            if (name.isEmpty() || domain.isEmpty()) continue
            val host = domain.trimStart('.')
            val path = c.optString("path", "/").ifEmpty { "/" }
            val sb = StringBuilder().append(name).append('=').append(c.optString("value"))
            // __Host- cookies carry no Domain; host-only cookies stay host-only
            if (!c.optBoolean("hostOnly") && !name.startsWith("__Host-")) sb.append("; Domain=").append(domain)
            sb.append("; Path=").append(if (name.startsWith("__Host-")) "/" else path)
            if (c.optBoolean("secure") || name.startsWith("__Secure-") || name.startsWith("__Host-")) sb.append("; Secure")
            if (c.optBoolean("httpOnly")) sb.append("; HttpOnly")
            val exp = c.optDouble("exp", 0.0)
            if (exp > 0) sb.append("; Expires=").append(httpDate.format(Date((exp * 1000).toLong())))
            cm.setCookie("https://$host$path", sb.toString())
            n++
            if (host.endsWith("youtube.com") && (name == "SAPISID" || name == "__Secure-3PAPISID")) hasSid = true
        }
        cm.flush()
        Log.i(TAG, "copied $n cookies (signed in: $hasSid)")
        return if (hasSid) n else 0
    }
}

/** The sign-in page in GeckoView, reporting into the same [LoginWebViewState] as the WebView. */
@Composable
fun GeckoLoginBrowser(
    url: String,
    state: LoginWebViewState,
    onPageChanged: () -> Unit,
    modifier: Modifier,
) {
    val session = remember {
        GeckoSession(
            GeckoSessionSettings.Builder()
                .usePrivateMode(false)
                .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
                .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
                .build(),
        )
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    DisposableEffect(session) {
        HqGecko.listen { onPageChanged() }
        onDispose {
            HqGecko.listen(null)
            runCatching { session.close() }
            if (HqGecko.signedIn) HqGecko.restartApp(context)
        }
    }
    AndroidView(
        modifier = modifier,
        factory = { context ->
            val rt = HqGecko.runtime(context)
            session.progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStart(s: GeckoSession, u: String) {
                    state.currentUrl = u
                    onPageChanged()
                }

                override fun onPageStop(s: GeckoSession, success: Boolean) {
                    onPageChanged()
                }

                override fun onProgressChange(s: GeckoSession, progress: Int) {
                    state.progress = progress / 100f
                }
            }
            session.contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onTitleChange(s: GeckoSession, title: String?) {
                    state.title = title
                }
            }
            session.navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onCanGoBack(s: GeckoSession, canGoBack: Boolean) {
                    state.canGoBack = canGoBack
                }
            }
            state.back = { session.goBack() }
            state.submitNext = null
            if (!session.isOpen) session.open(rt)
            session.loadUri(url)
            GeckoView(context).apply {
                setSession(session)
                isFocusable = true
                isFocusableInTouchMode = true
                requestFocus()
            }
        },
    )
}
