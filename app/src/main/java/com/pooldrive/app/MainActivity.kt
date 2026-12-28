package com.pooldrive.app

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.*
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val SCOPE = "https://www.googleapis.com/auth/drive.file"

class MainActivity : ComponentActivity() {
    private lateinit var summary: TextView
    private lateinit var status: TextView
    private lateinit var accountList: LinearLayout
    private lateinit var fileList: LinearLayout
    private val buttons = mutableListOf<Button>()
    private val quotas = mutableMapOf<String, Quota>()
    private var consent: CompletableDeferred<ActivityResult>? = null

    private val prefs by lazy { getSharedPreferences("accounts", MODE_PRIVATE) }
    private var accounts: Set<String>
        get() = prefs.getStringSet("names", emptySet())!!.toSet()
        set(value) { prefs.edit().putStringSet("names", value).apply() }

    private val chooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        if (result.resultCode == Activity.RESULT_OK && name != null) run("Connecting $name…") {
            token(name, interactive = true)
            accounts = accounts + name
            refresh()
        }
    }

    private val consentScreen = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        consent?.complete(it)
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) chooseTarget(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        summary = text("", 22f)
        status = text("", 14f)
        accountList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fileList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(summary)
        root.addView(status)
        root.addView(accountList)
        root.addView(button("Add Google account") {
            chooser.launch(AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"), null, null, null, null))
        })
        root.addView(button("Upload files") {
            if (accounts.isEmpty()) status.text = "Add an account first."
            else picker.launch(arrayOf("*/*"))
        })
        root.addView(button("Refresh") { run("Refreshing…") { refresh() } })
        root.addView(text("Files", 18f))
        root.addView(fileList)
        setContentView(ScrollView(this).apply { addView(root) })
        run("Loading…") { refresh() }
    }

    private fun text(value: String, sp: Float) = TextView(this).apply {
        text = value
        textSize = sp
        setPadding(0, 12, 0, 12)
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
        buttons += this
    }

    private fun bytes(n: Long) = Formatter.formatShortFileSize(this, n)

    /** Runs one job at a time, with the buttons disabled and errors shown on screen. */
    private fun run(message: String, job: suspend () -> Unit) {
        buttons.forEach { it.isEnabled = false }
        status.text = message
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lifecycleScope.launch {
            try {
                job()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = e.message ?: e.toString()
            } finally {
                buttons.forEach { it.isEnabled = true }
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    /** Gets an access token for one account, showing Google's consent screen only if interactive. */
    private suspend fun token(name: String, interactive: Boolean = false): String {
        val client = Identity.getAuthorizationClient(this)
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE)))
            .setAccount(Account(name, "com.google"))
            .build()
        var result = suspendCancellableCoroutine { cont ->
            client.authorize(request)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
        if (result.hasResolution()) {
            check(interactive) { "$name needs sign-in again. Tap Add Google account and pick it." }
            val waiting = CompletableDeferred<ActivityResult>()
            consent = waiting
            consentScreen.launch(IntentSenderRequest.Builder(result.pendingIntent!!.intentSender).build())
            val answer = waiting.await()
            check(answer.resultCode == Activity.RESULT_OK) { "Sign-in cancelled." }
            result = client.getAuthorizationResultFromIntent(answer.data)
        }
        return result.accessToken ?: error("Google returned no access token.")
    }

    private suspend fun refresh() {
        quotas.clear()
        accountList.removeAllViews()
        fileList.removeAllViews()
        val problems = mutableListOf<String>()
        for (name in accounts.sorted()) {
            try {
                val t = token(name)
                val (quota, files) = withContext(Dispatchers.IO) { Drive.quota(t) to Drive.files(t) }
                quotas[name] = quota
                showAccount(name, quota)
                files.forEach { showFile(name, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problems += "$name: ${e.message}"
                showAccount(name, null)
            }
        }
        val limited = quotas.values.filter { it.limit != null }
        val unlimited = quotas.size - limited.size
        summary.text = if (quotas.isEmpty()) "No storage yet" else
            "${bytes(limited.sumOf { it.free })} free of ${bytes(limited.sumOf { it.limit!! })}" +
            if (unlimited > 0) "\n+ $unlimited account(s) with no limit" else ""
        status.text = problems.joinToString("\n")
    }

    private fun showAccount(name: String, quota: Quota?) {
        val label = when {
            quota == null -> "$name\nUnavailable"
            quota.limit == null -> "$name\n${bytes(quota.used)} used, no limit"
            else -> "$name\n${bytes(quota.free)} free of ${bytes(quota.limit)}"
        }
        val row = text("$label  (hold to remove)", 15f)
        row.setOnLongClickListener {
            if (buttons.first().isEnabled) AlertDialog.Builder(this)
                .setMessage("Remove $name from this app? Its files stay in Drive.")
                .setPositiveButton("Remove") { _, _ -> run("Removing…") { accounts = accounts - name; refresh() } }
                .setNegativeButton("Cancel", null)
                .show()
            true
        }
        accountList.addView(row)
        val limit = quota?.limit ?: return
        if (limit <= 0) return
        accountList.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = (quota.used * 1000.0 / limit).toInt()
        })
    }

    private fun showFile(account: String, file: DriveFile) {
        val row: View = text("${file.name}\n${bytes(file.size)} · $account", 14f)
        row.setOnClickListener {
            if (file.link.isNotEmpty()) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(file.link)))
        }
        fileList.addView(row)
    }

    private fun chooseTarget(uris: List<Uri>) {
        val names = accounts.sorted()
        val options = (listOf("Automatic (most free space)") + names).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Upload to")
            .setItems(options) { _, i -> upload(uris, if (i == 0) null else names[i - 1]) }
            .show()
    }

    private fun upload(uris: List<Uri>, target: String?) = run("Preparing…") {
        val failed = mutableListOf<String>()
        for ((index, uri) in uris.withIndex()) {
            var name = "file"
            var temp: File? = null
            try {
                var size = -1L
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val s = c.getColumnIndex(OpenableColumns.SIZE)
                        if (n >= 0) name = c.getString(n) ?: name
                        if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                    }
                }
                if (size < 0) {
                    // Some providers hide the size, so copy the file first to measure it.
                    val copy = File.createTempFile("upload", null, cacheDir)
                    temp = copy
                    withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(uri)!!.use { src -> copy.outputStream().use { src.copyTo(it) } }
                    }
                    size = copy.length()
                }

                // Re-read quotas so files uploaded a moment ago are counted.
                val candidates = if (target != null) listOf(target) else accounts.toList()
                var best: Pair<String, Long>? = null
                for (account in candidates) {
                    try {
                        val t = token(account)
                        val free = withContext(Dispatchers.IO) { Drive.quota(t) }.free
                        if (free >= size && free > (best?.second ?: -1L)) best = account to free
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (target != null) throw e
                    }
                }
                val account = best?.first ?: error("No account has room for ${bytes(size)}.")

                val t = token(account)
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                val label = "Uploading ${index + 1}/${uris.size}: $name"
                status.text = label
                withContext(Dispatchers.IO) {
                    val input = temp?.inputStream() ?: contentResolver.openInputStream(uri)!!
                    input.use {
                        Drive.upload(t, name, mime, size, it) { percent ->
                            runOnUiThread { status.text = "$label ($percent%)" }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += "$name: ${e.message}"
            } finally {
                temp?.delete()
            }
        }
        refresh()
        val result = if (failed.isEmpty()) "Upload finished." else "Failed:\n" + failed.joinToString("\n")
        status.text = listOf(result, status.text.toString()).filter { it.isNotEmpty() }.joinToString("\n")
    }
}
