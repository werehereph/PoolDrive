package com.pooldrive.app

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** limit is null when Google reports no storage limit for the account. */
data class Quota(val limit: Long?, val used: Long) {
    val free: Long get() = limit?.let { (it - used).coerceAtLeast(0) } ?: Long.MAX_VALUE
}

data class DriveFile(val name: String, val size: Long, val link: String)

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
            val url = "$API/files?q=trashed%3Dfalse&pageSize=200&orderBy=createdTime%20desc" +
                "&fields=nextPageToken,files(name,size,webViewLink)" +
                if (page.isEmpty()) "" else "&pageToken=$page"
            val res = open(url, token).json()
            val list = res.getJSONArray("files")
            for (i in 0 until list.length()) {
                val f = list.getJSONObject(i)
                out += DriveFile(f.getString("name"), f.optString("size", "0").toLong(), f.optString("webViewLink"))
            }
            page = res.optString("nextPageToken")
        } while (page.isNotEmpty())
        return out
    }

    fun upload(token: String, name: String, mime: String, size: Long, input: InputStream, onProgress: (Int) -> Unit) {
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
        put.check()
    }
}
