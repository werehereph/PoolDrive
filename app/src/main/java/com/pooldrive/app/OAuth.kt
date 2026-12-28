package com.pooldrive.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.widget.Toast
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

private const val REDIRECT = "pooldrive://auth"
private const val MS = "https://login.microsoftonline.com/common/oauth2/v2.0"
private const val MS_SCOPE = "Files.ReadWrite.AppFolder User.Read offline_access"

fun HttpURLConnection.reply(): JSONObject {
    val ok = responseCode in 200..299
    val text = (if (ok) inputStream else errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
    if (!ok) throw IOException("Error $responseCode: ${text.take(200)}")
    return if (text.startsWith("{")) JSONObject(text) else JSONObject()
}

fun request(url: String, method: String, token: String?, type: String? = null, body: ByteArray? = null, length: Int = body?.size ?: 0): HttpURLConnection {
    val c = URL(url).openConnection() as HttpURLConnection
    c.requestMethod = method
    c.connectTimeout = 30_000
    c.readTimeout = 120_000
    if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
    if (type != null) c.setRequestProperty("Content-Type", type)
    if (body != null) {
        c.doOutput = true
        c.outputStream.use { it.write(body, 0, length) }
    }
    return c
}

/** Sign-in for providers that use a browser page. Tokens stay on this phone. */
object OAuth {
    private val cache = mutableMapOf<String, Pair<String, Long>>()
    private fun prefs(c: Context) = c.getSharedPreferences("oauth", Context.MODE_PRIVATE)

    fun pools(c: Context) = prefs(c).all.keys.filter { '|' in it }.sorted()
        .map { Pool(it.substringBefore('|'), it.substringAfter('|')) }

    fun remove(c: Context, p: Pool) {
        cache.remove("${p.provider}|${p.email}")
        prefs(c).edit().remove("${p.provider}|${p.email}").apply()
    }

    private fun encode(bytes: ByteArray) =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun form(values: Map<String, String>) =
        values.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }

    private fun id(provider: String) = if (provider == "onedrive") Keys.ONEDRIVE else Keys.DROPBOX

    fun start(a: Activity, provider: String) {
        if (id(provider).isEmpty()) {
            Toast.makeText(a, "Add this provider's app ID to Keys.kt first.", Toast.LENGTH_LONG).show()
            return
        }
        val random = ByteArray(48).also { SecureRandom().nextBytes(it) }
        val verifier = encode(random)
        val state = encode(ByteArray(16).also { SecureRandom().nextBytes(it) })
        prefs(a).edit().putString("verifier", verifier).putString("state", state).putString("provider", provider).apply()
        val values = mutableMapOf(
            "client_id" to id(provider), "response_type" to "code", "redirect_uri" to REDIRECT, "state" to state,
            "code_challenge" to encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())),
            "code_challenge_method" to "S256"
        )
        val base = if (provider == "onedrive") {
            values["scope"] = MS_SCOPE
            values["prompt"] = "select_account"
            "$MS/authorize"
        } else {
            values["token_access_type"] = "offline"
            "https://www.dropbox.com/oauth2/authorize"
        }
        a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$base?${form(values)}")))
    }

    private fun tokenCall(provider: String, values: Map<String, String>): JSONObject {
        val url = if (provider == "onedrive") "$MS/token" else "https://api.dropboxapi.com/oauth2/token"
        val body = form(values + ("client_id" to id(provider))).toByteArray()
        return request(url, "POST", null, "application/x-www-form-urlencoded", body).reply()
    }

    suspend fun finish(c: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val p = prefs(c)
        check(uri.getQueryParameter("state") == p.getString("state", null)) { "Sign-in expired. Try again." }
        val code = uri.getQueryParameter("code") ?: error("Sign-in was cancelled.")
        val provider = p.getString("provider", "")!!
        val t = tokenCall(provider, mapOf("grant_type" to "authorization_code", "code" to code,
            "redirect_uri" to REDIRECT, "code_verifier" to p.getString("verifier", "")!!))
        val access = t.getString("access_token")
        val email = if (provider == "onedrive") {
            val me = request("https://graph.microsoft.com/v1.0/me", "GET", access).reply()
            me.optString("mail").takeIf { it.isNotEmpty() && it != "null" } ?: me.getString("userPrincipalName")
        } else {
            request("https://api.dropboxapi.com/2/users/get_current_account", "POST", access, "application/json", "null".toByteArray())
                .reply().getString("email")
        }
        p.edit().putString("$provider|$email", t.getString("refresh_token")).remove("verifier").remove("state").apply()
    }

    @Synchronized
    fun token(c: Context, p: Pool): String {
        val key = "${p.provider}|${p.email}"
        cache[key]?.let { if (System.currentTimeMillis() < it.second) return it.first }
        val refresh = prefs(c).getString(key, null) ?: error("Sign in to ${p.title} again.")
        val values = mutableMapOf("grant_type" to "refresh_token", "refresh_token" to refresh)
        if (p.provider == "onedrive") values["scope"] = MS_SCOPE
        val t = tokenCall(p.provider, values)
        t.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { prefs(c).edit().putString(key, it).apply() }
        val access = t.getString("access_token")
        cache[key] = access to System.currentTimeMillis() + (t.optLong("expires_in", 3600) - 120) * 1000
        return access
    }
}

class AuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data ?: return finish()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                OAuth.finish(applicationContext, uri)
            } catch (e: Exception) {
                Toast.makeText(applicationContext, e.message ?: "Sign-in failed.", Toast.LENGTH_LONG).show()
            }
            startActivity(Intent(this@AuthActivity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }
    }
}
