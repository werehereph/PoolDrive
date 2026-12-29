package com.pooldrive.app

import org.json.JSONObject
import java.io.InputStream

/** A file's id is its path inside the app's folder. */
object Dropbox {
    private const val API = "https://api.dropboxapi.com/2"

    private fun call(t: String, path: String, args: JSONObject?) =
        request("$API/$path", "POST", t, "application/json", (args?.toString() ?: "null").toByteArray()).reply()

    /** Header values must be plain ASCII, so other characters are escaped. */
    private fun header(json: JSONObject) = json.toString().map {
        if (it.code < 127) it.toString() else String.format("\\u%04x", it.code)
    }.joinToString("")

    fun quota(t: String): Quota {
        val r = call(t, "users/get_space_usage", null)
        return Quota(r.getJSONObject("allocation").getLong("allocated"), r.getLong("used"))
    }

    fun files(t: String): List<DriveFile> {
        val out = mutableListOf<DriveFile>()
        var page = call(t, "files/list_folder", JSONObject().put("path", ""))
        while (true) {
            val items = page.getJSONArray("entries")
            for (i in 0 until items.length()) {
                val f = items.getJSONObject(i)
                if (f.getString(".tag") == "file") out += DriveFile(f.getString("path_lower"), f.getString("name"), f.getLong("size"), "", isoTime(f.optString("server_modified")))
            }
            if (!page.getBoolean("has_more")) return out
            page = call(t, "files/list_folder/continue", JSONObject().put("cursor", page.getString("cursor")))
        }
    }

    fun upload(t: String, name: String, size: Long, input: InputStream, onProgress: (Int) -> Unit): String {
        fun send(path: String, args: JSONObject, data: ByteArray, n: Int): JSONObject {
            val c = java.net.URL("https://content.dropboxapi.com/2/files/$path").openConnection() as java.net.HttpURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer $t")
            c.setRequestProperty("Dropbox-API-Arg", header(args))
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(n)
            c.outputStream.use { it.write(data, 0, n) }
            return c.reply()
        }
        val chunk = ByteArray(8 * 1024 * 1024)
        val session = send("upload_session/start", JSONObject(), chunk, 0).getString("session_id")
        var sent = 0L
        fun cursor() = JSONObject().put("session_id", session).put("offset", sent)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            send("upload_session/append_v2", JSONObject().put("cursor", cursor()), chunk, n)
            sent += n
            if (size > 0) onProgress((sent * 100 / size).toInt())
        }
        val commit = JSONObject().put("path", "/$name").put("mode", "add").put("autorename", true)
        return send("upload_session/finish", JSONObject().put("cursor", cursor()).put("commit", commit), chunk, 0).getString("path_lower")
    }

    fun downloadUrl(t: String, id: String): String =
        call(t, "files/get_temporary_link", JSONObject().put("path", id)).getString("link")

    fun rename(t: String, id: String, name: String): String =
        call(t, "files/move_v2", JSONObject().put("from_path", id).put("to_path", "/$name"))
            .getJSONObject("metadata").getString("path_lower")

    fun delete(t: String, id: String) { call(t, "files/delete_v2", JSONObject().put("path", id)) }

    private fun links(t: String, id: String) =
        call(t, "sharing/list_shared_links", JSONObject().put("path", id).put("direct_only", true)).getJSONArray("links")

    fun share(t: String, id: String): String {
        val existing = links(t, id)
        if (existing.length() > 0) return existing.getJSONObject(0).getString("url")
        return call(t, "sharing/create_shared_link_with_settings", JSONObject().put("path", id)).getString("url")
    }

    fun unshare(t: String, id: String) {
        val list = links(t, id)
        for (i in 0 until list.length()) {
            call(t, "sharing/revoke_shared_link", JSONObject().put("url", list.getJSONObject(i).getString("url")))
        }
    }
}
