package com.pooldrive.app

import org.json.JSONObject
import java.io.DataInputStream
import java.io.InputStream
import java.net.URLEncoder

object OneDrive {
    private const val API = "https://graph.microsoft.com/v1.0/me/drive"
    private const val JSON = "application/json"
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun quota(t: String): Quota {
        val q = request(API, "GET", t).reply().getJSONObject("quota")
        return Quota(q.getLong("total"), q.getLong("used"))
    }

    fun files(t: String): List<DriveFile> {
        val out = mutableListOf<DriveFile>()
        var url = "$API/special/approot/children?$" + "top=200&" + "$" + "expand=thumbnails"
        while (url.isNotEmpty()) {
            val page = request(url, "GET", t).reply()
            val items = page.getJSONArray("value")
            for (i in 0 until items.length()) {
                val f = items.getJSONObject(i)
                if (f.has("file")) out += DriveFile(f.getString("id"), f.getString("name"), f.optLong("size"), f.optString("webUrl"), isoTime(f.optString("createdDateTime")),
                    f.optJSONArray("thumbnails")?.optJSONObject(0)?.optJSONObject("medium")?.optString("url") ?: "")
            }
            url = page.optString("@odata.nextLink")
        }
        return out
    }

    fun upload(t: String, name: String, size: Long, input: InputStream, onProgress: (Int) -> Unit): String {
        val path = "$API/special/approot:/${enc(name)}:"
        if (size == 0L) return request("$path/content?@microsoft.graph.conflictBehavior=rename", "PUT", t, "application/octet-stream", ByteArray(0)).reply().getString("id")
        val start = JSONObject().put("item", JSONObject().put("@microsoft.graph.conflictBehavior", "rename"))
        val url = request("$path/createUploadSession", "POST", t, JSON, start.toString().toByteArray()).reply().getString("uploadUrl")
        val data = DataInputStream(input)
        val chunk = ByteArray(10 * 1024 * 1024) // must be a multiple of 320 KiB
        var sent = 0L
        while (true) {
            val n = minOf(chunk.size.toLong(), size - sent).toInt()
            data.readFully(chunk, 0, n)
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.requestMethod = "PUT"
            c.doOutput = true
            c.setRequestProperty("Content-Range", "bytes $sent-${sent + n - 1}/$size")
            c.setFixedLengthStreamingMode(n)
            c.outputStream.use { it.write(chunk, 0, n) }
            val reply = c.reply()
            sent += n
            onProgress((sent * 100 / size).toInt())
            if (sent >= size) return reply.getString("id")
        }
    }

    fun downloadUrl(t: String, id: String): String =
        request("$API/items/$id", "GET", t).reply().getString("@microsoft.graph.downloadUrl")

    fun rename(t: String, id: String, name: String): String {
        val c = java.net.URL("$API/items/$id").openConnection() as java.net.HttpURLConnection
        c.requestMethod = "PATCH" // supported by Android's HttpURLConnection
        c.setRequestProperty("Authorization", "Bearer $t")
        c.setRequestProperty("Content-Type", JSON)
        c.doOutput = true
        c.outputStream.use { it.write(JSONObject().put("name", name).toString().toByteArray()) }
        c.reply()
        return id
    }

    fun delete(t: String, id: String) { request("$API/items/$id", "DELETE", t).reply() }

    fun share(t: String, id: String): String {
        val body = JSONObject().put("type", "view").put("scope", "anonymous").toString().toByteArray()
        return request("$API/items/$id/createLink", "POST", t, JSON, body).reply().getJSONObject("link").getString("webUrl")
    }

    fun unshare(t: String, id: String) {
        val list = request("$API/items/$id/permissions", "GET", t).reply().getJSONArray("value")
        for (i in 0 until list.length()) {
            val p = list.getJSONObject(i)
            if (p.optJSONObject("link")?.optString("scope") == "anonymous") {
                request("$API/items/$id/permissions/${p.getString("id")}", "DELETE", t).reply()
            }
        }
    }
}
