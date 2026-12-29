package com.pooldrive.app

import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Koofr REST calls, signed in with email + app password. All functions block. */
object Koofr {
    private const val BASE = "https://app.koofr.net"

    private fun open(url: String, email: String, password: String) =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            val basic = Base64.encodeToString("$email:$password".toByteArray(), Base64.NO_WRAP)
            setRequestProperty("Authorization", "Basic $basic")
        }

    private fun HttpURLConnection.check() {
        if (responseCode == 401) throw IOException("Koofr refused the sign-in. Use an app password, not your normal password.")
        if (responseCode !in 200..299) throw IOException("Koofr error $responseCode")
    }

    private fun HttpURLConnection.json(): JSONObject {
        check()
        return JSONObject(inputStream.bufferedReader().use { it.readText() })
    }

    private fun primaryMount(email: String, password: String): JSONObject {
        val mounts = open("$BASE/api/v2/mounts", email, password).json().getJSONArray("mounts")
        for (i in 0 until mounts.length()) {
            val m = mounts.getJSONObject(i)
            if (m.optBoolean("isPrimary")) return m
        }
        if (mounts.length() == 0) throw IOException("No Koofr storage found.")
        return mounts.getJSONObject(0)
    }

    /** Koofr reports space in MiB. */
    fun quota(email: String, password: String): Quota {
        val m = primaryMount(email, password)
        return Quota(m.getLong("spaceTotal") * 1024 * 1024, m.getLong("spaceUsed") * 1024 * 1024)
    }

    /** Lists files in the top folder, which is where this app uploads. */
    fun files(email: String, password: String): List<DriveFile> {
        val id = primaryMount(email, password).getString("id")
        val list = open("$BASE/api/v2/mounts/$id/files/list?path=%2F", email, password).json().getJSONArray("files")
        val out = mutableListOf<DriveFile>()
        for (i in 0 until list.length()) {
            val f = list.getJSONObject(i)
            if (f.optString("type") == "file") out += DriveFile(f.getString("name"), f.getString("name"), f.optLong("size"), "$BASE/", f.optLong("modified"))
        }
        return out
    }

    fun upload(email: String, password: String, name: String, size: Long, input: InputStream, onProgress: (Int) -> Unit): String {
        val id = primaryMount(email, password).getString("id")
        val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val boundary = "pooldrive${System.currentTimeMillis()}"
        val safeName = name.replace("\"", "_").replace("\r", "_").replace("\n", "_")
        val head = ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n").toByteArray()
        val tail = "\r\n--$boundary--\r\n".toByteArray()

        // autorename keeps an existing file with the same name from being replaced.
        val url = "$BASE/content/api/v2/mounts/$id/files/put?path=%2F&filename=$encoded&autorename=true&info=true"
        val post = open(url, email, password).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setFixedLengthStreamingMode(head.size + size + tail.size)
        }
        post.outputStream.use { out ->
            out.write(head)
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
            out.write(tail)
        }
        // Koofr may have added a number to the name, so report the one it used.
        return post.json().optString("name", name)
    }

    private fun path(name: String) = "%2F" + URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    fun auth(email: String, password: String) =
        "Basic " + Base64.encodeToString("$email:$password".toByteArray(), Base64.NO_WRAP)

    fun downloadUrl(email: String, password: String, name: String): String {
        val id = primaryMount(email, password).getString("id")
        return "$BASE/content/api/v2/mounts/$id/files/get?path=${path(name)}"
    }

    private fun links(email: String, password: String, id: String, name: String): List<JSONObject> {
        val list = open("$BASE/api/v2/mounts/$id/links", email, password).json().getJSONArray("links")
        return (0 until list.length()).map { list.getJSONObject(it) }.filter { it.optString("path") == "/$name" }
    }

    /** Returns a public link to the file, reusing one if it exists. */
    fun share(email: String, password: String, name: String): String {
        val id = primaryMount(email, password).getString("id")
        val link = links(email, password, id, name).firstOrNull() ?: run {
            val c = open("$BASE/api/v2/mounts/$id/links", email, password).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            c.outputStream.use { it.write(JSONObject().put("path", "/$name").toString().toByteArray()) }
            c.json()
        }
        return link.optString("shortUrl").ifEmpty { link.getString("url") }
    }

    fun unshare(email: String, password: String, name: String) {
        val id = primaryMount(email, password).getString("id")
        for (link in links(email, password, id, name)) {
            open("$BASE/api/v2/mounts/$id/links/${link.getString("id")}", email, password)
                .apply { requestMethod = "DELETE" }
                .check()
        }
    }

    fun rename(email: String, password: String, old: String, new: String) {
        val id = primaryMount(email, password).getString("id")
        val c = open("$BASE/api/v2/mounts/$id/files/rename?path=${path(old)}", email, password).apply {
            requestMethod = "PUT"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        c.outputStream.use { it.write(JSONObject().put("name", new).toString().toByteArray()) }
        c.check()
    }

    fun delete(email: String, password: String, name: String) {
        val id = primaryMount(email, password).getString("id")
        open("$BASE/api/v2/mounts/$id/files/remove?path=${path(name)}", email, password)
            .apply { requestMethod = "DELETE" }
            .check()
    }
}
