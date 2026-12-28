package com.pooldrive.app

import android.accounts.Account
import android.content.Context
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

val FILE_SCOPES = listOf("https://www.googleapis.com/auth/drive.file")
val SYNC_SCOPES = FILE_SCOPES + "https://www.googleapis.com/auth/drive.appdata"

/** One connected storage account. provider is "google" or "koofr". */
data class Pool(val provider: String, val email: String) {
    val title: String get() = when (provider) {
        "google" -> "Google Drive"
        "onedrive" -> "OneDrive"
        "dropbox" -> "Dropbox"
        else -> "Koofr"
    }
    fun key(file: DriveFile) = "$provider|$email|${file.id}"
}

fun authRequest(email: String, scopes: List<String>): AuthorizationRequest =
    AuthorizationRequest.builder()
        .setRequestedScopes(scopes.map { Scope(it) })
        .setAccount(Account(email, "com.google"))
        .build()

/** Access token without showing any screen, so it also works from the upload service. */
suspend fun silentToken(context: Context, email: String, scopes: List<String> = FILE_SCOPES): String {
    val result = suspendCancellableCoroutine { cont ->
        Identity.getAuthorizationClient(context).authorize(authRequest(email, scopes))
            .addOnSuccessListener { cont.resume(it) }
            .addOnFailureListener { cont.resumeWithException(it) }
    }
    check(!result.hasResolution()) { "$email needs sign-in. Tap the account on the home screen." }
    return result.accessToken ?: error("Google returned no access token for $email.")
}

/**
 * The list of accounts and folders. When signed in, the copy in Google Drive is the master
 * and every change is read, edited and written back.
 */
object Store {
    private val lock = Mutex()

    private fun prefs(c: Context) = c.getSharedPreferences("store", Context.MODE_PRIVATE)

    fun login(c: Context): String? = prefs(c).getString("login", null)

    private fun empty() = JSONObject()
        .put("google", JSONArray()).put("koofr", JSONObject())
        .put("folders", JSONArray()).put("where", JSONObject())

    fun config(c: Context): JSONObject {
        prefs(c).getString("json", null)?.let { return JSONObject(it) }
        // First run of this version: bring over accounts saved by the previous one.
        val config = empty()
        c.getSharedPreferences("accounts", Context.MODE_PRIVATE).getStringSet("names", emptySet())!!
            .forEach { config.getJSONArray("google").put(it) }
        c.getSharedPreferences("koofr", Context.MODE_PRIVATE).all
            .forEach { (k, v) -> config.getJSONObject("koofr").put(k, v) }
        save(c, config)
        return config
    }

    private fun save(c: Context, config: JSONObject) {
        prefs(c).edit().putString("json", config.toString()).apply()
    }

    fun strings(array: JSONArray) = (0 until array.length()).map { array.getString(it) }

    fun pools(c: Context): List<Pool> {
        val config = config(c)
        val koofr = config.getJSONObject("koofr").keys().asSequence().toList()
        return strings(config.getJSONArray("google")).sorted().map { Pool("google", it) } +
            koofr.sorted().map { Pool("koofr", it) } + OAuth.pools(c)
    }

    /** Folders are stored as paths such as "Trips/2026". Parents are always included. */
    fun folders(c: Context): List<String> = strings(config(c).getJSONArray("folders"))
        .flatMap { it.split('/').runningReduce { path, part -> "$path/$part" } }
        .distinct().sorted()

    fun parent(path: String) = path.substringBeforeLast('/', "")

    fun within(path: String, folder: String) = path == folder || path.startsWith("$folder/")

    fun folderOf(c: Context, key: String): String = config(c).getJSONObject("where").optString(key)

    private suspend fun remote(c: Context, email: String): JSONObject? {
        val token = silentToken(c, email, SYNC_SCOPES)
        return withContext(Dispatchers.IO) { Drive.readConfig(token) }?.let { JSONObject(it) }
    }

    private suspend fun push(c: Context, email: String, config: JSONObject) {
        val token = silentToken(c, email, SYNC_SCOPES)
        withContext(Dispatchers.IO) { Drive.writeConfig(token, config.toString()) }
    }

    suspend fun change(c: Context, edit: (JSONObject) -> Unit): Unit = lock.withLock {
        val email = login(c)
        val config = (if (email != null) remote(c, email) else null) ?: config(c)
        edit(config)
        if (email != null) push(c, email, config)
        save(c, config)
    }

    suspend fun pull(c: Context): Unit = lock.withLock {
        val email = login(c) ?: return@withLock
        remote(c, email)?.let { save(c, it) }
    }

    /** Joins what is on this phone with what was saved before. The caller has already got consent. */
    suspend fun signIn(c: Context, email: String): Unit = lock.withLock {
        val local = config(c)
        val merged = remote(c, email) ?: empty()
        val google = (strings(merged.getJSONArray("google")) + strings(local.getJSONArray("google")) + email).distinct()
        merged.put("google", JSONArray(google))
        val koofr = local.getJSONObject("koofr")
        koofr.keys().forEach { merged.getJSONObject("koofr").put(it, koofr.getString(it)) }
        val folders = strings(merged.getJSONArray("folders")) + strings(local.getJSONArray("folders"))
        merged.put("folders", JSONArray(folders.distinct()))
        val where = local.getJSONObject("where")
        where.keys().forEach { merged.getJSONObject("where").put(it, where.getString(it)) }
        push(c, email, merged)
        save(c, merged)
        prefs(c).edit().putString("login", email).apply()
    }

    fun signOut(c: Context) {
        prefs(c).edit().remove("login").putString("json", empty().toString()).apply()
    }

    fun koofrPassword(c: Context, email: String): String = config(c).getJSONObject("koofr").optString(email)
}

/** The same actions for every provider. */
private object Cloud0 {
    /** Makes the file public and returns the address to send to people. */
    suspend fun share(c: Context, p: Pool, file: DriveFile): String {
        if (p.provider == "google") {
            val token = silentToken(c, p.email)
            withContext(Dispatchers.IO) { Drive.share(token, file.id) }
            return file.link.ifEmpty { "https://drive.google.com/file/d/${file.id}/view" }
        }
        val pass = Store.koofrPassword(c, p.email)
        return withContext(Dispatchers.IO) { Koofr.share(p.email, pass, file.id) }
    }

    suspend fun unshare(c: Context, p: Pool, file: DriveFile) {
        if (p.provider == "google") {
            val token = silentToken(c, p.email)
            withContext(Dispatchers.IO) { Drive.unshare(token, file.id) }
        } else {
            val pass = Store.koofrPassword(c, p.email)
            withContext(Dispatchers.IO) { Koofr.unshare(p.email, pass, file.id) }
        }
    }

    /** The address of a file's contents and the Authorization header it needs. */
    suspend fun download(c: Context, p: Pool, file: DriveFile): Pair<String, String> = withContext(Dispatchers.IO) {
        if (p.provider == "google") Drive.downloadUrl(file.id) to "Bearer ${silentToken(c, p.email)}"
        else Store.koofrPassword(c, p.email).let { Koofr.downloadUrl(p.email, it, file.name) to Koofr.auth(p.email, it) }
    }

    suspend fun quota(c: Context, p: Pool): Quota {
        if (p.provider == "google") {
            val t = silentToken(c, p.email)
            return withContext(Dispatchers.IO) { Drive.quota(t) }
        }
        val pass = Store.koofrPassword(c, p.email)
        return withContext(Dispatchers.IO) { Koofr.quota(p.email, pass) }
    }

    suspend fun files(c: Context, p: Pool): List<DriveFile> {
        if (p.provider == "google") {
            val t = silentToken(c, p.email)
            return withContext(Dispatchers.IO) { Drive.files(t) }
        }
        val pass = Store.koofrPassword(c, p.email)
        return withContext(Dispatchers.IO) { Koofr.files(p.email, pass) }
    }

    /** Returns the new file's id. */
    suspend fun upload(
        c: Context, p: Pool, name: String, mime: String, size: Long,
        open: () -> InputStream, onProgress: (Int) -> Unit
    ): String {
        if (p.provider == "google") {
            val t = silentToken(c, p.email)
            return withContext(Dispatchers.IO) { open().use { Drive.upload(t, name, mime, size, it, onProgress) } }
        }
        val pass = Store.koofrPassword(c, p.email)
        return withContext(Dispatchers.IO) { open().use { Koofr.upload(p.email, pass, name, size, it, onProgress) } }
    }

    /** Returns the file's id after renaming. Koofr identifies files by name. */
    suspend fun rename(c: Context, p: Pool, file: DriveFile, name: String): String {
        if (p.provider == "google") {
            val t = silentToken(c, p.email)
            withContext(Dispatchers.IO) { Drive.rename(t, file.id, name) }
            return file.id
        }
        val pass = Store.koofrPassword(c, p.email)
        withContext(Dispatchers.IO) { Koofr.rename(p.email, pass, file.id, name) }
        return name
    }

    suspend fun delete(c: Context, p: Pool, file: DriveFile) {
        if (p.provider == "google") {
            val t = silentToken(c, p.email)
            withContext(Dispatchers.IO) { Drive.trash(t, file.id) }
        } else {
            val pass = Store.koofrPassword(c, p.email)
            withContext(Dispatchers.IO) { Koofr.delete(p.email, pass, file.id) }
        }
    }
}

/** Sends each request to the provider that holds the file. */
object Cloud {
    private fun extra(p: Pool) = p.provider == "onedrive" || p.provider == "dropbox"
    private fun one(p: Pool) = p.provider == "onedrive"
    private suspend fun <T> io(c: Context, p: Pool, block: (String) -> T): T =
        withContext(Dispatchers.IO) { block(OAuth.token(c, p)) }

    suspend fun share(c: Context, p: Pool, f: DriveFile): String =
        if (!extra(p)) Cloud0.share(c, p, f)
        else io(c, p) { if (one(p)) OneDrive.share(it, f.id) else Dropbox.share(it, f.id) }

    suspend fun unshare(c: Context, p: Pool, f: DriveFile) {
        if (!extra(p)) Cloud0.unshare(c, p, f)
        else io(c, p) { if (one(p)) OneDrive.unshare(it, f.id) else Dropbox.unshare(it, f.id) }
    }

    /** These two hand out temporary addresses that need no Authorization header. */
    suspend fun download(c: Context, p: Pool, f: DriveFile): Pair<String, String> =
        if (!extra(p)) Cloud0.download(c, p, f)
        else io(c, p) { (if (one(p)) OneDrive.downloadUrl(it, f.id) else Dropbox.downloadUrl(it, f.id)) to "" }

    suspend fun quota(c: Context, p: Pool): Quota =
        if (!extra(p)) Cloud0.quota(c, p)
        else io(c, p) { if (one(p)) OneDrive.quota(it) else Dropbox.quota(it) }

    suspend fun files(c: Context, p: Pool): List<DriveFile> =
        if (!extra(p)) Cloud0.files(c, p)
        else io(c, p) { if (one(p)) OneDrive.files(it) else Dropbox.files(it) }

    suspend fun upload(
        c: Context, p: Pool, name: String, mime: String, size: Long,
        open: () -> InputStream, onProgress: (Int) -> Unit
    ): String =
        if (!extra(p)) Cloud0.upload(c, p, name, mime, size, open, onProgress)
        else io(c, p) { t ->
            open().use {
                if (one(p)) OneDrive.upload(t, name, size, it, onProgress) else Dropbox.upload(t, name, size, it, onProgress)
            }
        }

    suspend fun rename(c: Context, p: Pool, f: DriveFile, name: String): String =
        if (!extra(p)) Cloud0.rename(c, p, f, name)
        else io(c, p) { if (one(p)) OneDrive.rename(it, f.id, name) else Dropbox.rename(it, f.id, name) }

    suspend fun delete(c: Context, p: Pool, f: DriveFile) {
        if (!extra(p)) Cloud0.delete(c, p, f)
        else io(c, p) { if (one(p)) OneDrive.delete(it, f.id) else Dropbox.delete(it, f.id) }
    }
}
