package com.pooldrive.app

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.*
import java.io.File
import java.io.InputStream
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val SCOPE = "https://www.googleapis.com/auth/drive.file"
private val BLUE = Color.parseColor("#0B57D0")
private val PALE_BLUE = Color.parseColor("#DBE7FB")
private val BACKGROUND = Color.parseColor("#F3F6FB")
private val INK = Color.parseColor("#101828")
private val GREY = Color.parseColor("#475467")
private val TRACK = Color.parseColor("#E4E9F2")

/** One connected storage account. provider is "google" or "koofr". */
data class Pool(val provider: String, val email: String) {
    val title: String get() = if (provider == "google") "Google Drive" else "Koofr"
}

private enum class Screen { HOME, ADD, UPLOAD, FILES }

class MainActivity : ComponentActivity() {
    private var screen = Screen.HOME
    private var busy = false
    private var message = ""
    private var selected: List<Uri> = emptyList()
    private val quotas = mutableMapOf<Pool, Quota>()
    private val files = mutableListOf<Pair<Pool, DriveFile>>()
    private var statusView: TextView? = null
    private var progressBar: ProgressBar? = null
    private var consent: CompletableDeferred<ActivityResult>? = null

    private val prefs by lazy { getSharedPreferences("accounts", MODE_PRIVATE) }
    private val koofrPasswords by lazy { getSharedPreferences("koofr", MODE_PRIVATE) }
    private var googleNames: Set<String>
        get() = prefs.getStringSet("names", emptySet())!!.toSet()
        set(value) { prefs.edit().putStringSet("names", value).apply() }

    private fun pools(): List<Pool> =
        googleNames.sorted().map { Pool("google", it) } + koofrPasswords.all.keys.sorted().map { Pool("koofr", it) }

    private val chooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        if (result.resultCode == Activity.RESULT_OK && name != null) job("Connecting $name…") {
            token(name, interactive = true)
            googleNames = googleNames + name
            screen = Screen.HOME
            refresh()
        }
    }

    private val consentScreen = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        consent?.complete(it)
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        chosen(uris)
    }

    private val gallery = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            // Several items arrive in clipData, a single one in data.
            val clip = data.clipData
            val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri }
                else listOfNotNull(data.data)
            chosen(uris)
        }
    }

    private fun chosen(uris: List<Uri>) {
        if (uris.isEmpty()) return
        selected = uris
        show(Screen.UPLOAD)
    }

    private fun chooseSource() {
        if (pools().isEmpty()) return show(Screen.ADD)
        AlertDialog.Builder(this)
            .setTitle("Choose from")
            .setItems(arrayOf("Gallery (photos and videos)", "Other files")) { _, which ->
                if (which == 0) openGallery() else picker.launch(arrayOf("*/*"))
            }
            .show()
    }

    private fun openGallery() {
        val intent = Intent(Intent.ACTION_PICK)
            .setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            gallery.launch(intent)
        } catch (e: ActivityNotFoundException) {
            picker.launch(arrayOf("image/*", "video/*"))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        window.statusBarColor = BACKGROUND
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (busy) return
                if (screen == Screen.HOME) finish() else show(Screen.HOME)
            }
        })
        render()
        job("Loading…") { refresh() }
    }

    private fun show(next: Screen) {
        screen = next
        message = ""
        render()
    }

    // ---- drawing helpers ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(2), stroke)
    }

    private fun label(value: String, sp: Float, color: Int = INK, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun card(color: Int = Color.WHITE, radius: Int = 16, stroke: Int? = null) = column().apply {
        background = shape(color, radius, stroke)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun pill(value: String, fill: Int, textColor: Int, stroke: Int? = null, onClick: () -> Unit) =
        label(value, 16f, textColor, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(52)
            background = shape(fill, 28, stroke)
            alpha = if (busy) 0.5f else 1f
            setOnClickListener { if (!busy) onClick() }
        }

    private fun bar(used: Long, total: Long, fill: Int, track: Int) =
        ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = if (total > 0) (used * 1000.0 / total).toInt() else 0
            progressTintList = ColorStateList.valueOf(fill)
            progressBackgroundTintList = ColorStateList.valueOf(track)
        }

    private fun LinearLayout.put(view: View, top: Int = 12) {
        addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }

    private fun bytes(n: Long): String = when {
        n >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", n / (1L shl 30).toDouble())
        n >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", n / (1L shl 20).toDouble())
        else -> "${n / 1024} KB"
    }

    // ---- screens ----

    private fun render() {
        statusView = null
        progressBar = null
        val body = column().apply { setPadding(dp(20), dp(20), dp(20), dp(12)) }
        val footer = column().apply { setPadding(dp(20), dp(8), dp(20), dp(20)) }

        if (screen != Screen.HOME) {
            val back = label("← Back", 16f, BLUE, true).apply {
                minHeight = dp(44)
                setOnClickListener { if (!busy) show(Screen.HOME) }
            }
            body.put(back, 0)
        }
        when (screen) {
            Screen.HOME -> home(body, footer)
            Screen.ADD -> add(body)
            Screen.UPLOAD -> uploadScreen(body, footer)
            Screen.FILES -> filesScreen(body, footer)
        }
        statusView = label(message, 14f, GREY).also { body.put(it) }

        val root = column().apply { setBackgroundColor(BACKGROUND) }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(footer)
        setContentView(root)
    }

    private fun home(body: LinearLayout, footer: LinearLayout) {
        body.put(label("PoolDrive", 26f, bold = true), 0)

        val limited = quotas.values.filter { it.limit != null }
        val total = limited.sumOf { it.limit!! }
        val free = limited.sumOf { it.free }
        val unlimited = quotas.size - limited.size
        val summary = card(BLUE, 24).apply { setPadding(dp(24), dp(24), dp(24), dp(24)) }
        summary.put(label("Free space across ${quotas.size} account(s)", 14f, Color.WHITE), 0)
        summary.put(label(bytes(free), 44f, Color.WHITE, true), 4)
        summary.put(bar(total - free, total, Color.WHITE, Color.parseColor("#5B8FE0")), 4)
        val extra = if (unlimited > 0) " · $unlimited with no limit" else ""
        summary.put(label("${bytes(total - free)} used of ${bytes(total)}$extra", 14f, Color.WHITE), 4)
        body.put(summary, 16)

        body.put(label("Accounts", 17f, bold = true), 20)
        val pools = pools()
        if (pools.isEmpty()) body.put(label("No accounts yet.", 14f, GREY))
        for (pool in pools) {
            val quota = quotas[pool]
            val right = when {
                quota == null -> "Unavailable"
                quota.limit == null -> "No limit"
                else -> "${bytes(quota.free)} free"
            }
            val row = card()
            row.put(label(pool.email, 15f, bold = true), 0)
            row.put(label("${pool.title} · $right", 14f, GREY), 2)
            quota?.limit?.let { row.put(bar(quota.used, it, BLUE, TRACK), 4) }
            row.setOnLongClickListener { if (!busy) confirmRemove(pool); true }
            body.put(row)
        }
        if (pools.isNotEmpty()) body.put(label("Hold an account to remove it.", 12f, GREY), 6)
        body.put(pill("+ Add account", BACKGROUND, BLUE, BLUE) { show(Screen.ADD) }, 16)
        body.put(pill("Refresh", BACKGROUND, GREY) { job("Refreshing…") { refresh() } }, 4)

        val row = LinearLayout(this)
        row.addView(pill("Files", PALE_BLUE, BLUE) { show(Screen.FILES) }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(pill("Upload", BLUE, Color.WHITE) { chooseSource() }, LinearLayout.LayoutParams(0, -2, 2f).apply { leftMargin = dp(12) })
        footer.put(row, 0)
    }

    private fun add(body: LinearLayout) {
        body.put(label("Add storage", 26f, bold = true))
        fun option(name: String, detail: String, onClick: (() -> Unit)?) {
            val c = if (onClick != null) card(Color.WHITE, 16, BLUE) else card(Color.parseColor("#E8ECF3"))
            c.put(label(name, 17f, bold = true), 0)
            c.put(label(detail, 14f, GREY), 4)
            if (onClick != null) c.setOnClickListener { if (!busy) onClick() }
            body.put(c, 14)
        }
        option("Google Drive", "15 GB free, shared with Gmail and Photos") {
            chooser.launch(AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"), null, null, null, null))
        }
        option("Koofr", "10 GB free. Sign in with an app password") { askKoofr() }
        option("MEGA", "Coming later", null)
        option("Box", "Coming later", null)
        option("pCloud", "Coming later", null)
        option("Dropbox", "Coming later", null)
    }

    private fun uploadScreen(body: LinearLayout, footer: LinearLayout) {
        body.put(label("Upload", 26f, bold = true))
        val info = card()
        info.put(label("${selected.size} file(s) selected", 15f, bold = true), 0)
        progressBar = bar(0, 1, BLUE, TRACK).also { info.put(it, 8) }
        body.put(info, 14)

        val sheet = card(Color.WHITE, 24)
        sheet.put(label("Upload to", 18f, bold = true), 0)
        sheet.put(pill("Automatic (most free space)", PALE_BLUE, INK) { upload(null) })
        for (pool in pools()) {
            val free = quotas[pool]?.let { if (it.limit == null) "no limit" else "${bytes(it.free)} free" } ?: "unavailable"
            sheet.put(pill("${pool.email} · $free", Color.WHITE, INK) { upload(pool) }, 4)
        }
        footer.put(sheet, 0)
    }

    private fun filesScreen(body: LinearLayout, footer: LinearLayout) {
        body.put(label("All files", 26f, bold = true))
        if (files.isEmpty()) body.put(label("No files yet.", 14f, GREY))
        for ((pool, file) in files) {
            val row = card()
            row.put(label(file.name, 15f, bold = true), 0)
            row.put(label("${bytes(file.size)} · ${pool.email}", 14f, GREY), 4)
            row.setOnClickListener {
                if (file.link.isNotEmpty()) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(file.link)))
            }
            body.put(row)
        }
        footer.put(pill("Upload", BLUE, Color.WHITE) { chooseSource() }, 0)
    }

    private fun confirmRemove(pool: Pool) {
        AlertDialog.Builder(this)
            .setMessage("Remove ${pool.email} from this app? Its files stay in ${pool.title}.")
            .setPositiveButton("Remove") { _, _ ->
                if (pool.provider == "google") googleNames = googleNames - pool.email
                else koofrPasswords.edit().remove(pool.email).apply()
                job("Removing…") { refresh() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askKoofr() {
        val email = EditText(this).apply {
            hint = "Koofr email"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val password = EditText(this).apply {
            hint = "App password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val form = column().apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(label("Make one at app.koofr.net > Preferences > Password > App passwords.", 14f, GREY))
            addView(email)
            addView(password)
        }
        AlertDialog.Builder(this)
            .setTitle("Add Koofr")
            .setView(form)
            .setPositiveButton("Connect") { _, _ ->
                val user = email.text.toString().trim()
                val pass = password.text.toString().trim()
                if (user.isNotEmpty() && pass.isNotEmpty()) job("Connecting $user…") {
                    withContext(Dispatchers.IO) { Koofr.quota(user, pass) }
                    koofrPasswords.edit().putString(user, pass).apply()
                    screen = Screen.HOME
                    refresh()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- work ----

    /** Runs one task at a time and shows errors on screen. */
    private fun job(start: String, task: suspend () -> Unit) {
        busy = true
        message = start
        render()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lifecycleScope.launch {
            message = ""
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message ?: e.toString()
            } finally {
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                render()
            }
        }
    }

    /** Gets a Google access token, showing the consent screen only if interactive. */
    private suspend fun token(name: String, interactive: Boolean = false): String {
        val client = Identity.getAuthorizationClient(this)
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE)))
            .setAccount(Account(name, "com.google"))
            .build()
        try {
            var result = suspendCancellableCoroutine { cont ->
                client.authorize(request)
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resumeWithException(it) }
            }
            if (result.hasResolution()) {
                check(interactive) { "$name needs sign-in again. Add it again from Add account." }
                val waiting = CompletableDeferred<ActivityResult>()
                consent = waiting
                consentScreen.launch(IntentSenderRequest.Builder(result.pendingIntent!!.intentSender).build())
                val answer = waiting.await()
                // Read the result even when "cancelled", because it carries Google's error code.
                val data = answer.data ?: error("Google sign-in closed without an answer. $SETUP_HINT")
                result = client.getAuthorizationResultFromIntent(data)
            }
            return result.accessToken ?: error("Google returned no access token. $SETUP_HINT")
        } catch (e: ApiException) {
            error("Google sign-in failed (code ${e.statusCode}: ${e.status.statusMessage}). $SETUP_HINT")
        }
    }

    private suspend fun quotaOf(pool: Pool): Quota {
        if (pool.provider == "google") {
            val t = token(pool.email)
            return withContext(Dispatchers.IO) { Drive.quota(t) }
        }
        val pass = koofrPasswords.getString(pool.email, "")!!
        return withContext(Dispatchers.IO) { Koofr.quota(pool.email, pass) }
    }

    private suspend fun filesOf(pool: Pool): List<DriveFile> {
        if (pool.provider == "google") {
            val t = token(pool.email)
            return withContext(Dispatchers.IO) { Drive.files(t) }
        }
        val pass = koofrPasswords.getString(pool.email, "")!!
        return withContext(Dispatchers.IO) { Koofr.files(pool.email, pass) }
    }

    private suspend fun refresh() {
        quotas.clear()
        files.clear()
        val problems = mutableListOf<String>()
        for (pool in pools()) {
            try {
                quotas[pool] = quotaOf(pool)
                files.addAll(filesOf(pool).map { pool to it })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problems += "${pool.email}: ${e.message}"
            }
        }
        message = problems.joinToString("\n")
    }

    private suspend fun send(pool: Pool, name: String, mime: String, size: Long, open: () -> InputStream, onProgress: (Int) -> Unit) {
        if (pool.provider == "google") {
            val t = token(pool.email)
            withContext(Dispatchers.IO) { open().use { Drive.upload(t, name, mime, size, it, onProgress) } }
        } else {
            val pass = koofrPasswords.getString(pool.email, "")!!
            withContext(Dispatchers.IO) { open().use { Koofr.upload(pool.email, pass, name, size, it, onProgress) } }
        }
    }

    private fun upload(target: Pool?) = job("Preparing…") {
        val failed = mutableListOf<String>()
        val uris = selected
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
                var best: Pool? = null
                var bestFree = -1L
                for (pool in if (target != null) listOf(target) else pools()) {
                    try {
                        val free = quotaOf(pool).free
                        if (free >= size && free > bestFree) { best = pool; bestFree = free }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (target != null) throw e
                    }
                }
                val pool = best ?: error("No account has room for ${bytes(size)}.")

                val text = "Uploading ${index + 1}/${uris.size}: $name to ${pool.email}"
                statusView?.text = text
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                val copy = temp
                send(pool, name, mime, size, { copy?.inputStream() ?: contentResolver.openInputStream(uri)!! }) { percent ->
                    runOnUiThread {
                        statusView?.text = "$text ($percent%)"
                        progressBar?.progress = percent * 10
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
        selected = emptyList()
        screen = Screen.HOME
        refresh()
        val result = if (failed.isEmpty()) "Upload finished." else "Failed:\n" + failed.joinToString("\n")
        message = listOf(result, message).filter { it.isNotEmpty() }.joinToString("\n")
    }

    companion object {
        private const val SETUP_HINT =
            "Check the Google Cloud setup: Android client with package com.pooldrive.app and the SHA-1 from the README, " +
                "and this Gmail added as a test user."
    }
}
