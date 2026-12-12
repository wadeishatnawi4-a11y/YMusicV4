package io.ymusic.android

import android.content.Context
import android.webkit.CookieManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.ymusic.ui.DeviceLinkQrCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Hongqi: sign in with a code, the way YouTube on a TV does (OAuth 2.0 device flow of the YouTube TV
 * client). The car shows a short code and a QR; the driver opens google.com/device on the phone,
 * types the code and signs in there, so the car's old WebView is never needed.
 *
 * The access token is handed to the engine as the cookie [COOKIE] on .youtube.com; the engine sends
 * it as "Authorization: Bearer …" when the jar has no SAPISID (engine-js cookies.ts / login.ts).
 * The refresh token stays in prefs and [startRefresher] renews the access token before it expires.
 *
 * EXPERIMENTAL: Google has been restricting this flow for non-Google clients; if YouTube refuses the
 * token the normal Google sign-in page still works where the WebView is new enough.
 */
object TvCodeSignIn {
    const val COOKIE = "HQ_OAUTH"
    private const val CLIENT_ID = "861556708454-d6dlm3lh05idd8npek18k6be8ba3oc68.apps.googleusercontent.com"
    private const val CLIENT_SECRET = "SboVhoG9s0rNafixCSGGKXAT"
    private const val SCOPE = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube"
    private const val PREFS = "hq_tv_oauth"

    data class Offer(val deviceCode: String, val userCode: String, val url: String, val interval: Int, val expiresIn: Int)

    private fun post(url: String, form: Map<String, String>): JSONObject {
        val body = form.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15000
        c.readTimeout = 15000
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(body.toByteArray()) }
        val stream = if (c.responseCode in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
        return runCatching { JSONObject(text) }.getOrDefault(JSONObject())
    }

    suspend fun offer(): Offer = withContext(Dispatchers.IO) {
        val j = post(
            "https://www.youtube.com/o/oauth2/device/code",
            mapOf("client_id" to CLIENT_ID, "scope" to SCOPE, "device_id" to java.util.UUID.randomUUID().toString().replace("-", ""), "device_model" to "ytlr::"),
        )
        val dc = j.optString("device_code")
        if (dc.isEmpty()) error(j.optString("error_description", j.optString("error", "no device code")))
        Offer(dc, j.optString("user_code"), j.optString("verification_url", "https://www.google.com/device"), j.optInt("interval", 5), j.optInt("expires_in", 1800))
    }

    /** Polls until the driver approves on the phone. Returns null while pending, throws on a hard error. */
    suspend fun poll(o: Offer): JSONObject? = withContext(Dispatchers.IO) {
        val j = post(
            "https://www.youtube.com/o/oauth2/token",
            mapOf("client_id" to CLIENT_ID, "client_secret" to CLIENT_SECRET, "code" to o.deviceCode, "grant_type" to "http://oauth.net/grant_type/device/1.0"),
        )
        when {
            j.has("access_token") -> j
            j.optString("error") in setOf("authorization_pending", "slow_down") -> null
            else -> error(j.optString("error_description", j.optString("error", "token error")))
        }
    }

    private suspend fun refresh(refreshToken: String): JSONObject? = withContext(Dispatchers.IO) {
        val j = post(
            "https://www.youtube.com/o/oauth2/token",
            mapOf("client_id" to CLIENT_ID, "client_secret" to CLIENT_SECRET, "refresh_token" to refreshToken, "grant_type" to "refresh_token"),
        )
        if (j.has("access_token")) j else null
    }

    fun save(context: Context, token: JSONObject) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        token.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { p.putString("refresh", it) }
        p.putString("access", token.optString("access_token"))
        p.putLong("exp", System.currentTimeMillis() + token.optLong("expires_in", 3600) * 1000)
        p.apply()
        setCookie(token.optString("access_token"), token.optLong("expires_in", 3600))
    }

    private fun setCookie(access: String, seconds: Long) {
        val cm = CookieManager.getInstance()
        for (host in listOf("https://www.youtube.com", "https://m.youtube.com")) {
            cm.setCookie(host, "$COOKIE=$access; Domain=.youtube.com; Path=/; Secure; Max-Age=$seconds")
        }
        cm.flush()
    }

    fun signOut(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        setCookie("", 0)
    }

    /** Renews the access token in the background while a refresh token is stored. */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun startRefresher(context: Context) {
        val app = context.applicationContext
        GlobalScope.launch(Dispatchers.IO) {
            while (isActive) {
                val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val rt = p.getString("refresh", null)
                if (rt != null) {
                    // The engine's sign-out wipes the jar: no HQ_OAUTH cookie left -> signed out.
                    val jar = runCatching { CookieManager.getInstance().getCookie("https://www.youtube.com") }.getOrNull() ?: ""
                    if (!jar.contains("$COOKIE=") || jar.contains("$COOKIE=;")) {
                        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
                    } else if (p.getLong("exp", 0) - System.currentTimeMillis() < 10 * 60 * 1000) {
                        runCatching { refresh(rt) }.getOrNull()?.let { save(app, it) }
                    }
                }
                delay(5 * 60 * 1000L)
            }
        }
    }
}

/** The "sign in with a code" panel shown under the login chrome's QR toggle. */
@Composable
fun TvCodeSignInScreen(loginStatus: suspend () -> Boolean, onComplete: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    var offer by remember { mutableStateOf<TvCodeSignIn.Offer?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        error = null
        offer = null
        try {
            val o = TvCodeSignIn.offer()
            offer = o
            val until = System.currentTimeMillis() + o.expiresIn * 1000L
            while (System.currentTimeMillis() < until) {
                delay(o.interval * 1000L)
                val tok = TvCodeSignIn.poll(o) ?: continue
                TvCodeSignIn.save(context, tok)
                delay(800)
                runCatching { loginStatus() }
                onComplete()
                return@LaunchedEffect
            }
            error = "انتهت صلاحية الكود، اضغط لطلب كود جديد"
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            error = "تعذّر تسجيل الدخول بالكود: " + (t.message ?: "")
        }
    }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val o = offer
        when {
            error != null -> {
                Text(error!!, style = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFFE53935)))
                Spacer(Modifier.height(16.dp))
                Box(
                    Modifier.clip(RoundedCornerShape(999.dp)).background(Color(0xFFE53935)).clickable { attempt++ }
                        .padding(horizontal = 28.dp, vertical = 12.dp),
                ) { Text("كود جديد", style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)) }
            }
            o == null -> CircularProgressIndicator(color = Color(0xFFE53935))
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.clip(RoundedCornerShape(20.dp)).background(Color.White).padding(14.dp)) {
                    DeviceLinkQrCode(o.url, Modifier.size(190.dp))
                }
                Spacer(Modifier.width(36.dp))
                Column {
                    Text("سجّل دخول من موبايلك", style = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold))
                    Spacer(Modifier.height(10.dp))
                    Text("١. امسح الرمز أو افتح: " + o.url.removePrefix("https://"), style = TextStyle(fontSize = 17.sp))
                    Spacer(Modifier.height(6.dp))
                    Text("٢. اكتب هذا الكود:", style = TextStyle(fontSize = 17.sp))
                    Spacer(Modifier.height(10.dp))
                    Text(
                        o.userCode,
                        style = TextStyle(fontSize = 44.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp, color = Color(0xFFE53935)),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("٣. اختر حسابك ووافق — والسيارة بتسجّل دخول لحالها", style = TextStyle(fontSize = 15.sp))
                }
            }
        }
    }
}
