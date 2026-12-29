package com.pooldrive.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** limit is null when Google reports no storage limit for the account. */
data class Quota(val limit: Long?, val used: Long) {
    val free: Long get() = limit?.let { (it - used).coerceAtLeast(0) } ?: Long.MAX_VALUE
}

data class DriveFile(val id: String, val name: String, val size: Long, val link: String, val time: Long = 0, val thumb: String = "")

/** ISO date from a provider, as milliseconds; 0 if missing. */
fun isoTime(s: String): Long = try { java.time.Instant.parse(s).toEpochMilli() } catch (e: Exception) { 0 }

/** Minimal Drive v3 REST calls. All functions block, so call them off the main thread. */
object Drive {
    private const val API = "https://www.googleapis.com/drive/v3"
    private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable"

    private fun open(url: String, token: String, method: String = "GET") =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 30_000
            readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer $token")
        }

    private fun HttpURLConnection.check() {
        if (responseCode !in 200..299) {
            val body = errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            throw IOException("Drive error $responseCode: ${body.take(200)}")
        }
    }

    private fun HttpURLConnection.json(): JSONObject {
        check()
        return JSONObject(inputStream.bufferedReader().use { it.readText() })
    }

    fun quota(token: String): Quota {
        val q = open("$API/about?fields=storageQuota", token).json().getJSONObject("storageQuota")
        return Quota(
            limit = if (q.has("limit")) q.getString("limit").toLong() else null,
            used = q.optString("usage", "0").toLong()
        )
    }

    fun files(token: String): List<DriveFile> {
        val out = mutableListOf<DriveFile>()
        var page = ""
        do {
            val url = "$API/files?q=trashed%3Dfalse%20and%20mimeType!%3D%27application%2Fvnd.google-apps.folder%27&pageSize=200&orderBy=createdTime%20desc" +
                "&fields=nextPageToken,files(id,name,size,webViewLink,createdTime,thumbnailLink)" +
                if (page.isEmpty()) "" else "&pageToken=$page"
            val res = open(url, token).json()
            val list = res.getJSONArray("files")
            for (i in 0 until list.length()) {
                val f = list.getJSONObject(i)
                out += DriveFile(f.getString("id"), f.getString("name"), f.optString("size", "0").toLong(), f.optString("webViewLink"), isoTime(f.optString("createdTime")), f.optString("thumbnailLink"))
            }
            page = res.optString("nextPageToken")
        } while (page.isNotEmpty())
        return out
    }

    fun upload(token: String, name: String, mime: String, size: Long, input: InputStream, onProgress: (Int) -> Unit): String {
        val start = open(UPLOAD, token, "POST").apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Type", mime)
            setRequestProperty("X-Upload-Content-Length", size.toString())
        }
        start.outputStream.use { it.write(JSONObject().put("name", name).toString().toByteArray()) }
        start.check()
        val session = start.getHeaderField("Location") ?: throw IOException("No upload address returned")

        val put = open(session, token, "PUT").apply {
            doOutput = true
            setRequestProperty("Content-Type", mime)
            setFixedLengthStreamingMode(size)
        }
        put.outputStream.use { out ->
            val buffer = ByteArray(256 * 1024)
            var sent = 0L
            var last = -1
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                sent += n
                val percent = if (size > 0) (sent * 100 / size).toInt() else 100
                if (percent != last) { last = percent; onProgress(percent) }
            }
        }
        return put.json().getString("id")
    }

    // HttpURLConnection has no PATCH, so Google's method-override header is used.
    private fun patch(url: String, token: String, body: String) {
        val c = open(url, token, "POST").apply {
            doOutput = true
            setRequestProperty("X-HTTP-Method-Override", "PATCH")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        c.outputStream.use { it.write(body.toByteArray()) }
        c.check()
    }

    fun downloadUrl(id: String) = "$API/files/$id?alt=media"

    /** Lets anyone holding the link view and download the file, with no account. */
    fun share(token: String, id: String) {
        val c = open("$API/files/$id/permissions", token, "POST").apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        c.outputStream.use { it.write(JSONObject().put("role", "reader").put("type", "anyone").toString().toByteArray()) }
        c.check()
    }

    fun unshare(token: String, id: String) {
        val c = open("$API/files/$id/permissions/anyoneWithLink", token, "DELETE")
        // 404 means it was not shared.
        if (c.responseCode != 404) c.check()
    }

    fun rename(token: String, id: String, name: String) =
        patch("$API/files/$id", token, JSONObject().put("name", name).toString())

    /** Moves the file to Drive's trash, so it can still be recovered. */
    fun trash(token: String, id: String) =
        patch("$API/files/$id", token, JSONObject().put("trashed", true).toString())

    // ---- the synced settings file, kept in the app's hidden Drive folder ----

    private fun configId(token: String): String? {
        val list = open("$API/files?spaces=appDataFolder&q=name%3D%27pooldrive.json%27&orderBy=createdTime&fields=files(id)", token)
            .json().getJSONArray("files")
        return if (list.length() == 0) null else list.getJSONObject(0).getString("id")
    }

    fun readConfig(token: String): String? {
        val id = configId(token) ?: return null
        val c = open("$API/files/$id?alt=media", token)
        c.check()
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    fun writeConfig(token: String, text: String) {
        val data = text.toByteArray()
        val id = configId(token)
        if (id != null) {
            patch("https://www.googleapis.com/upload/drive/v3/files/$id?uploadType=media", token, text)
            return
        }
        val start = open(UPLOAD, token, "POST").apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        val meta = JSONObject().put("name", "pooldrive.json").put("parents", JSONArray().put("appDataFolder"))
        start.outputStream.use { it.write(meta.toString().toByteArray()) }
        start.check()
        val session = start.getHeaderField("Location") ?: throw IOException("No upload address returned")
        val put = open(session, token, "PUT").apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        put.outputStream.use { it.write(data) }
        put.check()
    }
}
