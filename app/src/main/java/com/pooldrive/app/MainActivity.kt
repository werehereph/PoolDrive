package com.pooldrive.app

import android.Manifest
import android.accounts.AccountManager
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.util.Base64
import android.widget.Switch
import androidx.annotation.RequiresApi
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import kotlinx.coroutines.*
import org.json.JSONArray
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val BLUE = Color.parseColor("#0B57D0")
private val NAVY = Color.parseColor("#0A2A5E")
private var PALE_BLUE = 0
private var BACKGROUND = 0
private var SURFACE = 0
private var INK = 0
private var GREY = 0
private var TRACK = 0
private var BORDER = 0

private fun palette(dark: Boolean) {
    fun c(light: String, night: String) = Color.parseColor(if (dark) night else light)
    PALE_BLUE = c("#DBE7FB", "#1D3461")
    BACKGROUND = c("#F5F6F8", "#0F1115")
    SURFACE = c("#FFFFFF", "#1A1D23")
    INK = c("#101828", "#F2F4F7")
    GREY = c("#475467", "#A7B0C0")
    TRACK = c("#E4E9F2", "#2A2F3A")
    BORDER = c("#DDE1E8", "#2F3541")
}

private enum class Screen { HOME, ADD, FILES, SETTINGS }

class MainActivity : ComponentActivity() {
    private var screen = Screen.HOME
    private var folder = ""
    private var busy = false
    private var message = ""
    private var signingIn = false
    private var refreshNeeded = false
    private var seenFinished = 0
    private var bannerShown = false
    private var menuOpen = false
    private var selecting = false
    private val selected = mutableSetOf<String>()
    private var scroll: ScrollView? = null
    private var scrollScreen = ""
    private val expanded = mutableSetOf<String>()
    private val quotas = mutableMapOf<Pool, Quota>()
    private val files = mutableListOf<Pair<Pool, DriveFile>>()
    private var bannerText: TextView? = null
    private var bannerBar: ProgressBar? = null
    private var consent: CompletableDeferred<ActivityResult>? = null

    private fun pools() = Store.pools(this)

    private val chooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        if (result.resultCode == Activity.RESULT_OK && name != null) connect(name, signingIn)
    }

    private val consentScreen = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        consent?.complete(it)
    }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        upload(uris)
    }

    private val mediaPicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        upload(uris)
    }

    private val gallery = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            // Several items arrive in clipData, a single one in data.
            val clip = data.clipData
            upload(if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data))
        }
    }

    private val notificationPermission: ActivityResultLauncher<String> =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { chooseSource() }

    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        message = if (granted) "Permission granted. Tap download again." else "Storage permission is needed to save files."
        render()
    }

    private fun download(list: List<Pair<Pool, DriveFile>>) {
        if (list.isEmpty()) return
        // Android 9 and older need permission to write to Downloads.
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) return storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        selecting = false
        selected.clear()
        job("Starting downloads…") {
            val taken = mutableSetOf<String>()
            val problems = mutableListOf<String>()
            for ((pool, file) in list) {
                try {
                    Downloads.start(this, pool, file, taken)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problems += "${file.name}: ${e.message}"
                }
            }
            val started = "${list.size - problems.size} download(s) started. Saving to Downloads/PoolDrive."
            message = (listOf(started) + problems).joinToString("\n")
        }
    }

    private fun openFile(pool: Pool, file: DriveFile): Unit = job("Opening ${file.name}…") {
        Toast.makeText(this, "Opening ${file.name}…", Toast.LENGTH_LONG).show()
        val view = Opener.intent(this, pool, file)
        try {
            startActivity(view)
        } catch (e: ActivityNotFoundException) {
            message = "No app on this phone can open ${file.name}. Use Download instead."
        }
    }

    private fun share(list: List<Pair<Pool, DriveFile>>) {
        if (list.isEmpty()) return
        val what = if (list.size == 1) list[0].second.name else "these ${list.size} files"
        confirm("Anyone with the link can open and download $what, with no account. Continue?", "Share") {
            selecting = false
            selected.clear()
            job("Creating links…") {
                val links = mutableListOf<String>()
                val problems = mutableListOf<String>()
                for ((pool, file) in list) {
                    try {
                        links += "${file.name}\n${Cloud.share(this, pool, file)}"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problems += "${file.name}: ${e.message}"
                    }
                }
                if (links.isNotEmpty()) {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, links.joinToString("\n\n"))
                    startActivity(Intent.createChooser(send, "Send link"))
                }
                message = problems.joinToString("\n")
            }
        }
    }

    /** Hands the files to the background service, so the app stays usable. */
    private fun upload(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val target = folder
        val form = column().apply { setPadding(dp(20), dp(8), dp(20), 0) }
        form.addView(label("Edit a name to rename it, or leave it as is.", 14f, GREY))
        val fields = uris.map { uri ->
            val original = displayName(uri)
            val dot = original.lastIndexOf('.')
            val ext = if (dot > 0) original.substring(dot) else ""
            val input = EditText(this).apply { setText(original.removeSuffix(ext)); setSingleLine() }
            form.addView(input)
            if (ext.isNotEmpty()) form.addView(label("File type: $ext", 12f, GREY))
            Triple(input, ext, original)
        }
        AlertDialog.Builder(this)
            .setTitle(if (uris.size == 1) "Rename before upload?" else "Rename ${uris.size} files before upload?")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Upload") { _, _ ->
                val names = fields.map { (input, ext, original) ->
                    val typed = input.text.toString().trim().replace('/', '_')
                    if (typed.isEmpty()) original else typed + ext
                }
                startUpload(uris, names, target)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun displayName(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "file"
    } catch (e: Exception) {
        "file"
    }

    private fun startUpload(uris: List<Uri>, names: List<String>, target: String) {
        val clip = ClipData.newRawUri("files", uris[0])
        uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        val intent = Intent(this, UploadService::class.java).putExtra("folder", target)
            .putExtra("names", names.toTypedArray())
        intent.clipData = clip
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startForegroundService(intent)
    }

    private fun uploadButton() = pill("Upload", BLUE, Color.WHITE) { chooseSource() }.apply {
        setOnLongClickListener { if (!busy) chooseOther(); true }
    }

    private fun chooseSource() {
        if (pools().isEmpty()) return show(Screen.ADD)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // Ask first, then open the picker. Uploading works even if the answer is no.
            val prefs = getSharedPreferences("ui", MODE_PRIVATE)
            if (!prefs.getBoolean("asked", false)) {
                prefs.edit().putBoolean("asked", true).apply()
                return notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }

    private fun chooseOther() {
        if (pools().isEmpty()) return show(Screen.ADD)
        AlertDialog.Builder(this)
            .setTitle("Choose from")
            .setItems(arrayOf("Photos (Gallery)", "Videos (Gallery)", "Photos and videos together", "Other files")) { _, which ->
                when (which) {
                    0 -> openGallery(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
                    1 -> openGallery(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/*")
                    2 -> mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    else -> picker.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    private fun openGallery(source: Uri, type: String) {
        val intent = Intent(Intent.ACTION_PICK)
            .setDataAndType(source, type)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            gallery.launch(intent)
        } catch (e: ActivityNotFoundException) {
            picker.launch(arrayOf(type))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val dark = flag("dark")
        setTheme(if (dark) R.style.AppThemeDark else R.style.AppTheme)
        super.onCreate(savedInstanceState)
        palette(dark)
        window.statusBarColor = BACKGROUND
        window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        if (savedInstanceState?.getBoolean("settings") == true) screen = Screen.SETTINGS
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })
        seenFinished = UploadState.finished
        render()
        job("Loading…") { refresh() }
        // Skip when Android rebuilds the screen, so the same share isn't asked about twice.
        if (savedInstanceState == null && !locked()) receiveShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!locked()) receiveShare(intent)
    }

    /** Uploads what another app, such as the gallery, sent with its Share button. */
    @Suppress("DEPRECATION")
    private fun receiveShare(intent: Intent) {
        val sent: List<Uri?> = when (intent.action) {
            Intent.ACTION_SEND -> listOf(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> return
        }
        // Only content addresses: a file path could point at this app's own private data.
        val uris = sent.filterNotNull().filter { it.scheme == "content" }
        if (pools().isEmpty()) {
            show(Screen.ADD)
            Toast.makeText(this, "Add a storage account first, then share again.", Toast.LENGTH_LONG).show()
        } else if (uris.isEmpty()) {
            Toast.makeText(this, "Only files can be uploaded.", Toast.LENGTH_LONG).show()
        } else {
            pickFolder("") {
                folder = it
                show(Screen.FILES)
                upload(uris)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Lock again after a minute away, but not while briefly picking a file or account.
        if (leftAt > 0 && System.currentTimeMillis() - leftAt > 60_000) {
            unlocked = false
            if (locked()) render()
        }
        leftAt = 0
        UploadState.listener = { uploadsChanged() }
        uploadsChanged()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("settings", screen == Screen.SETTINGS)
    }

    override fun onStop() {
        UploadState.listener = null
        leftAt = System.currentTimeMillis()
        prompted = false
        super.onStop()
    }

    private fun uploadsChanged() {
        if (UploadState.finished != seenFinished) {
            seenFinished = UploadState.finished
            refreshNeeded = true
        }
        if (refreshNeeded && !busy) {
            job("Refreshing…") { refresh() }
        } else if (bannerShown != (UploadState.active || UploadState.errors.isNotEmpty())) {
            render()
        } else {
            bannerText?.text = bannerLabel()
            bannerBar?.progress = UploadState.percent * 10
        }
    }

    private fun bannerLabel() =
        if (UploadState.active) "${UploadState.text} · ${UploadState.percent}%" else UploadState.errors.trim()

    private fun goBack() {
        if (locked()) return finish()
        if (busy) return
        when {
            selecting -> { selecting = false; selected.clear(); render() }
            screen == Screen.FILES && folder.isNotEmpty() -> { folder = Store.parent(folder); show(Screen.FILES) }
            screen != Screen.HOME -> show(Screen.HOME)
            else -> finish()
        }
    }

    private fun show(next: Screen) {
        screen = next
        selecting = false
        selected.clear()
        if (next == Screen.HOME) folder = ""
        message = ""
        render()
    }

    // ---- drawing helpers ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun label(value: String, sp: Float, color: Int = INK, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        typeface = resources.getFont(if (bold) R.font.inter_semibold else R.font.inter_regular)
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun card(color: Int = SURFACE, radius: Int = 10, stroke: Int? = BORDER) = column().apply {
        background = shape(color, radius, stroke)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun pill(value: String, fill: Int, textColor: Int, stroke: Int? = null, onClick: () -> Unit) =
        label(value, 16f, textColor, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(52)
            background = shape(fill, 8, stroke)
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

    /** One short line for a toast or popup instead of the full error. */
    private fun shortMessage(text: String): String {
        val first = text.substringBefore('\n')
        return when {
            "28433" in text -> "Account not signed in on this phone"
            "needs sign-in" in text -> "Sign-in needed"
            "Unable to resolve host" in text || "timeout" in text.lowercase() -> "No internet connection"
            "Google sign-in" in text -> "Google sign-in failed"
            first.length > 60 -> first.take(57) + "…"
            else -> first
        }
    }

    private fun render() {
        bannerText = null
        bannerBar = null
        if (locked()) return lockScreen()
        bannerShown = UploadState.active || UploadState.errors.isNotEmpty()
        val body = column().apply { setPadding(dp(20), dp(20), dp(20), dp(12)) }
        val footer = column().apply { setPadding(dp(20), dp(8), dp(20), dp(20)) }

        if (screen != Screen.HOME) {
            val back = label("← Back", 16f, BLUE, true).apply {
                minHeight = dp(44)
                setOnClickListener { goBack() }
            }
            body.put(back, 0)
        }
        if (bannerShown) {
            val banner = card()
            bannerText = label(bannerLabel(), 14f, INK).also { banner.put(it, 0) }
            if (UploadState.active) {
                bannerBar = bar(UploadState.percent.toLong(), 100, BLUE, TRACK).also { banner.put(it, 6) }
            } else {
                banner.setOnClickListener { UploadState.errors = ""; render() }
                banner.put(label("Tap to dismiss", 12f, GREY), 4)
            }
            body.put(banner, 8)
        }
        when (screen) {
            Screen.HOME -> home(body, footer)
            Screen.ADD -> add(body)
            Screen.FILES -> filesScreen(body, footer)
            Screen.SETTINGS -> settings(body)
        }
        if (message.isNotEmpty()) {
            Toast.makeText(this, shortMessage(message), Toast.LENGTH_SHORT).show()
            message = ""
        }

        val root = column().apply { setBackgroundColor(BACKGROUND) }
        val here = "$screen/$folder"
        val y = if (here == scrollScreen) scroll?.scrollY ?: 0 else 0
        val view = ScrollView(this).apply { addView(body) }
        scroll = view
        scrollScreen = here
        root.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(footer)
        setContentView(root)
        view.post { view.scrollTo(0, y) }
    }

    private fun home(body: LinearLayout, footer: LinearLayout) {
        header(body)

        val limited = quotas.values.filter { it.limit != null }
        val total = limited.sumOf { it.limit!! }
        val free = limited.sumOf { it.free }
        val unlimited = quotas.size - limited.size
        val summary = card(NAVY, 10, null).apply { setPadding(dp(20), dp(20), dp(20), dp(20)) }
        summary.put(section("STORAGE AVAILABLE", Color.parseColor("#B8C7E6")), 0)
        summary.put(label(bytes(free), 38f, Color.WHITE, true), 6)
        summary.put(bar(total - free, total, Color.WHITE, Color.parseColor("#3D5A8C")), 8)
        val extra = if (unlimited > 0) " · $unlimited with no limit" else ""
        summary.put(label("${bytes(total - free)} used of ${bytes(total)}$extra", 13f, Color.parseColor("#B8C7E6")), 6)
        body.put(summary, 16)

        body.put(section("STORAGE PROVIDERS", GREY), 24)
        val pools = pools()
        if (pools.isEmpty()) body.put(label("No accounts connected.", 14f, GREY), 8)
        for ((provider, group) in pools.groupBy { it.provider }) providerCard(body, provider, group)
        body.put(pill("+ Add account", SURFACE, BLUE, BORDER) { show(Screen.ADD) }, 12)

        val row = LinearLayout(this)
        row.addView(pill("Files", SURFACE, BLUE, BLUE) { show(Screen.FILES) }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(uploadButton(), LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        footer.put(row, 0)
    }

    private fun section(text: String, color: Int) = label(text, 12f, color, true).apply { letterSpacing = 0.08f }

    /** Logo and name, with refresh and sign-in or sign-out behind the Menu button. */
    private fun header(body: LinearLayout) {
        val login = Store.login(this)
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            contentDescription = "PoolDrive logo"
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        val titles = column()
        titles.addView(label("PoolDrive", 20f, INK, true))
        titles.addView(label(login ?: "Not signed in", 12f, GREY))
        row.addView(titles, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_menu)
            contentDescription = "Menu"
            background = shape(SURFACE, 8, BORDER)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnClickListener { menuOpen = !menuOpen; render() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        body.put(row, 8)

        if (!menuOpen) return
        val menu = card()
        menu.put(pill("Settings", SURFACE, INK, BORDER) { menuOpen = false; show(Screen.SETTINGS) }, 0)
        menu.put(pill("Refresh", SURFACE, INK, BORDER) { menuOpen = false; job("Refreshing…") { refresh() } }, 8)
        if (login == null) {
            menu.put(pill("Sign in to sync", BLUE, Color.WHITE) { menuOpen = false; pickGoogle(true) }, 8)
            menu.put(label("Lets another phone restore your accounts.", 12f, GREY), 6)
        } else {
            menu.put(pill("Sign out", SURFACE, INK, BORDER) { menuOpen = false; confirmSignOut() }, 8)
        }
        body.put(menu, 8)
    }

    /** One row per provider; tapping it shows that provider's accounts. */
    private fun providerCard(body: LinearLayout, provider: String, group: List<Pool>) {
        val open = provider in expanded
        val box = card()
        val head = column().apply { minimumHeight = dp(44) }
        val top = LinearLayout(this)
        top.addView(label(group.first().title, 16f, INK, true), LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(label(if (open) "▴" else "▾", 14f, GREY))
        head.put(top, 0)
        val free = group.mapNotNull { quotas[it] }.filter { it.limit != null }.sumOf { it.free }
        val offline = group.count { it !in quotas }
        var detail = "${group.size} account(s) · ${bytes(free)} free"
        if (offline > 0) detail += " · $offline to reconnect"
        head.put(label(detail, 13f, GREY), 2)
        head.setOnClickListener {
            if (!expanded.remove(provider)) expanded.add(provider)
            render()
        }
        box.put(head, 0)

        if (open) for (pool in group) {
            val quota = quotas[pool]
            val right = when {
                quota == null -> "Tap to reconnect"
                quota.limit == null -> "No limit"
                else -> "${bytes(quota.free)} free of ${bytes(quota.limit)}"
            }
            box.addView(View(this).apply { setBackgroundColor(BORDER) },
                LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(12) })
            val item = column()
            item.put(label(pool.email, 14f, INK, true), 0)
            item.put(label(right, 13f, GREY), 2)
            quota?.limit?.let { item.put(bar(quota.used, it, BLUE, TRACK), 4) }
            if (quota == null) item.setOnClickListener {
                if (!busy) { when (pool.provider) {
                    "google" -> connect(pool.email, false)
                    "koofr" -> askKoofr()
                    else -> OAuth.start(this, pool.provider)
                } }
            }
            item.setOnLongClickListener { if (!busy) confirmRemove(pool); true }
            box.put(item, 10)
        }
        if (open) box.put(label("Hold an account to remove it.", 12f, GREY), 10)
        body.put(box, 8)
    }

    private fun add(body: LinearLayout) {
        body.put(label("Add storage", 26f, bold = true))
        fun option(name: String, detail: String, onClick: (() -> Unit)?) {
            val c = if (onClick != null) card(SURFACE, 10, BLUE) else card(TRACK)
            c.put(label(name, 17f, bold = true), 0)
            c.put(label(detail, 14f, GREY), 4)
            if (onClick != null) c.setOnClickListener { if (!busy) onClick() }
            body.put(c, 14)
        }
        option("Google Drive", "15 GB free, shared with Gmail and Photos") { pickGoogle(false) }
        option("Koofr", "10 GB free. Sign in with an app password") { askKoofr() }
        option("OneDrive", "5 GB free") { OAuth.start(this, "onedrive") }
        option("Dropbox", "2 GB free") { OAuth.start(this, "dropbox") }
        option("MEGA", "Coming later", null)
        option("Box", "Coming later", null)
        option("pCloud", "Coming later", null)
        option("Dropbox", "Coming later", null)
    }

    private fun filesScreen(body: LinearLayout, footer: LinearLayout) {
        body.put(label(pathTitle(folder), 26f, bold = true))
        val folders = Store.folders(this)
        toolbar(body)
        if (!selecting) {
            for (name in folders.filter { Store.parent(it) == folder }) {
                val row = card(PALE_BLUE)
                row.put(label(name.substringAfterLast('/'), 16f, BLUE, true), 0)
                row.put(label("Folder · hold to rename or delete", 12f, GREY), 2)
                row.setOnClickListener { if (!busy) { folder = name; show(Screen.FILES) } }
                row.setOnLongClickListener { if (!busy) folderMenu(name); true }
                body.put(row)
            }
        }
        val shown = files.filter { (pool, file) ->
            val where = Store.folderOf(this, pool.key(file))
            if (folder.isEmpty()) where !in folders else where == folder
        }
        if (shown.isEmpty()) body.put(label("No files here yet.", 14f, GREY))
        if (shown.isNotEmpty() && !selecting) body.put(label("Hold a file to select several. Hold Upload for other files.", 12f, GREY))
        val view = viewOf(folder)
        if (view == GRID) grid(body, shown)
        else for ((pool, file) in shown) {
            val key = pool.key(file)
            val picked = key in selected
            val row = if (picked) card(PALE_BLUE, 10, BLUE) else card()
            val mark = if (!selecting) "" else if (picked) "☑  " else "☐  "
            val info = column()
            info.put(label(mark + file.name, 15f, bold = true), 0)
            val date = if (file.time > 0) " · " + java.text.SimpleDateFormat("MMM d, yyyy", Locale.US).format(java.util.Date(file.time)) else ""
            info.put(label("${bytes(file.size)}$date", 14f, GREY), 4)
            info.put(label(pool.email, 13f, GREY), 2)
            if (view == THUMBS) {
                val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                line.addView(thumbnail(pool, file), LinearLayout.LayoutParams(dp(56), dp(56)))
                line.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
                row.put(line, 0)
            } else row.put(info, 0)
            tapFile(row, pool, file)
            body.put(row)
        }

        fun buttons(left: View, right: View, top: Int) {
            val line = LinearLayout(this)
            line.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            line.addView(right, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
            footer.put(line, top)
        }
        if (selecting) {
            // Only what is on screen counts, in case a refresh removed or moved a file.
            val chosen = shown.filter { (pool, file) -> pool.key(file) in selected }
            val all = shown.isNotEmpty() && chosen.size == shown.size
            val top = LinearLayout(this)
            listOf(
                pill(if (all) "Select none" else "Select all", SURFACE, BLUE, BLUE) {
                    if (all) selected.clear() else shown.forEach { (pool, file) -> selected.add(pool.key(file)) }
                    render()
                },
                pill("Details", SURFACE, BLUE, BLUE) { showDetails(chosen) },
                pill("Cancel", SURFACE, INK, BORDER) { goBack() }
            ).forEachIndexed { n, button ->
                button.textSize = 14f
                top.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply { if (n > 0) leftMargin = dp(12) })
            }
            footer.put(top, 0)
            buttons(
                pill("Move (${chosen.size})", SURFACE, BLUE, BLUE) { move(chosen) },
                pill("Download (${chosen.size})", BLUE, Color.WHITE) { download(chosen) }, 8
            )
        } else {
            footer.put(uploadButton(), 0)
        }
    }

    private fun viewOf(path: String) =
        prefs().getInt("view:$path", if (flag("thumbs")) THUMBS else DETAILS)

    /** New folder and Item view, side by side. The view is remembered for each folder. */
    private fun toolbar(body: LinearLayout) {
        val line = LinearLayout(this)
        fun add(value: String, onClick: () -> Unit) {
            val gap = if (line.childCount > 0) dp(12) else 0
            line.addView(pill(value, SURFACE, BLUE, BLUE, onClick),
                LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = gap })
        }
        if (!selecting) add("+ New folder") { newFolder() }
        add("Item view ▾") { chooseView() }
        body.put(line)
    }

    private fun chooseView() {
        val path = folder
        AlertDialog.Builder(this)
            .setTitle("Item view")
            .setSingleChoiceItems(arrayOf("Details", "Thumbnails", "Grid"), viewOf(path)) { dialog, i ->
                prefs().edit().putInt("view:$path", i).apply()
                dialog.dismiss()
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun tapFile(view: View, pool: Pool, file: DriveFile) {
        val key = pool.key(file)
        view.setOnClickListener {
            if (!busy) { if (selecting) toggle(key) else fileMenu(pool, file) }
        }
        view.setOnLongClickListener {
            if (!busy) { selecting = true; toggle(key) }
            true
        }
    }

    /** Edge-to-edge square thumbnails, three per row. Tapping one shows its name and actions. */
    private fun grid(body: LinearLayout, shown: List<Pair<Pool, DriveFile>>) {
        if (shown.isEmpty()) return
        val size = resources.displayMetrics.widthPixels / 3
        val tiles = column()
        for (three in shown.chunked(3)) {
            val line = LinearLayout(this)
            for ((pool, file) in three) {
                val cell = android.widget.FrameLayout(this).apply { contentDescription = file.name }
                cell.addView(thumbnail(pool, file, 0), android.widget.FrameLayout.LayoutParams(-1, -1))
                if (selecting) {
                    val picked = pool.key(file) in selected
                    if (picked) cell.addView(View(this).apply { setBackgroundColor(Color.parseColor("#660B57D0")) },
                        android.widget.FrameLayout.LayoutParams(-1, -1))
                    val mark = label(if (picked) "✓" else "", 14f, Color.WHITE, true).apply {
                        gravity = Gravity.CENTER
                        background = shape(if (picked) BLUE else Color.parseColor("#55000000"), 12, Color.WHITE)
                    }
                    cell.addView(mark, android.widget.FrameLayout.LayoutParams(dp(24), dp(24)).apply {
                        setMargins(dp(6), dp(6), 0, 0)
                    })
                }
                tapFile(cell, pool, file)
                line.addView(cell, LinearLayout.LayoutParams(0, size, 1f))
            }
            // Empty places keep the last row's tiles the same size as the others.
            repeat(3 - three.size) { line.addView(View(this), LinearLayout.LayoutParams(0, size, 1f)) }
            tiles.addView(line)
        }
        // Reach past the page margins to both edges of the screen.
        body.clipToPadding = false
        body.addView(tiles, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(12)
            leftMargin = -dp(20)
            rightMargin = -dp(20)
        })
    }

    private fun day(time: Long) =
        java.text.SimpleDateFormat("MMM d, yyyy h:mm a", Locale.US).format(java.util.Date(time))

    private fun showDetails(list: List<Pair<Pool, DriveFile>>) {
        if (list.isEmpty()) {
            Toast.makeText(this, "Select a file first.", Toast.LENGTH_SHORT).show()
            return
        }
        fun about(pool: Pool, file: DriveFile) = listOfNotNull(
            "Name: ${file.name}",
            "Type: ${file.name.substringAfterLast('.', "unknown").uppercase()}",
            "Size: ${bytes(file.size)}",
            if (file.time > 0) "Date: ${day(file.time)}" else null,
            "Folder: ${pathTitle(Store.folderOf(this, pool.key(file)).ifEmpty { "" })}",
            "Stored in: ${pool.title}",
            "Account: ${pool.email}"
        ).joinToString("\n")
        val total = "${list.size} files, ${bytes(list.sumOf { it.second.size })} in total"
        val text = if (list.size == 1) about(list[0].first, list[0].second)
            else total + "\n\n" + list.joinToString("\n\n") { about(it.first, it.second) }
        AlertDialog.Builder(this)
            .setTitle("Details")
            .setMessage(text)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun toggle(key: String) {
        if (!selected.remove(key)) selected.add(key)
        render()
    }

    // ---- settings, thumbnails and lock ----

    private fun prefs() = getSharedPreferences("ui", MODE_PRIVATE)

    private fun flag(key: String) = prefs().getBoolean(key, false)

    private fun locked() = !unlocked && prefs().contains("hash")

    private fun settings(body: LinearLayout) {
        body.put(label("Settings", 26f, bold = true))
        fun option(name: String, on: Boolean, change: (Boolean) -> Unit) {
            val box = card()
            box.put(Switch(this).apply {
                text = name
                textSize = 16f
                setTextColor(INK)
                minHeight = dp(44)
                isChecked = on
                setOnCheckedChangeListener { _, value -> change(value) }
            }, 0)
            body.put(box, 12)
        }
        option("Dark theme", flag("dark")) { prefs().edit().putBoolean("dark", it).apply(); recreate() }
        val hasLock = prefs().contains("hash")
        option("App password", hasLock) { if (it) newPassword() else removePassword() }
        if (hasLock && Build.VERSION.SDK_INT >= 28) {
            option("Unlock with biometrics", flag("bio")) { on ->
                // Confirm that biometrics work before relying on them.
                if (on) biometric({ prefs().edit().putBoolean("bio", true).apply(); render() }, { render() })
                else prefs().edit().putBoolean("bio", false).apply()
            }
        }
    }

    private fun passwordField(text: String) = EditText(this).apply {
        hint = text
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    private fun hash(password: String, salt: String): String {
        val spec = PBEKeySpec(password.toCharArray(), salt.toByteArray(), 100_000, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return Base64.encodeToString(key, Base64.NO_WRAP)
    }

    private fun matches(password: String) =
        hash(password, prefs().getString("salt", "")!!) == prefs().getString("hash", null)

    private fun newPassword() {
        val first = passwordField("New password (4 or more)")
        val second = passwordField("Repeat password")
        val form = column().apply { setPadding(dp(20), dp(8), dp(20), 0); addView(first); addView(second) }
        AlertDialog.Builder(this)
            .setTitle("Set app password")
            .setView(form)
            .setPositiveButton("Save") { _, _ ->
                val value = first.text.toString()
                if (value.length >= 4 && value == second.text.toString()) {
                    val salt = java.util.UUID.randomUUID().toString()
                    prefs().edit().putString("salt", salt).putString("hash", hash(value, salt)).apply()
                    unlocked = true
                } else Toast.makeText(this, "Passwords too short or don't match", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { render() }
            .show()
    }

    private fun removePassword() {
        val input = passwordField("Current password")
        AlertDialog.Builder(this)
            .setTitle("Turn off app password")
            .setView(input)
            .setPositiveButton("Turn off") { _, _ ->
                if (matches(input.text.toString())) prefs().edit().remove("hash").remove("salt").remove("bio").apply()
                else Toast.makeText(this, "Wrong password", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { render() }
            .show()
    }

    private fun unlock() {
        unlocked = true
        render()
        receiveShare(intent)
        setIntent(Intent(this, MainActivity::class.java))
    }

    private fun lockScreen() {
        val root = column().apply {
            setBackgroundColor(BACKGROUND)
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        val input = passwordField("Password").apply { setTextColor(INK); setHintTextColor(GREY) }
        root.put(label("PoolDrive is locked", 22f, bold = true), 0)
        root.put(input, 16)
        root.put(label("Unlock", 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(52)
            background = shape(BLUE, 8)
            setOnClickListener {
                if (matches(input.text.toString())) unlock()
                else Toast.makeText(this@MainActivity, "Wrong password", Toast.LENGTH_SHORT).show()
            }
        }, 16)
        if (flag("bio") && Build.VERSION.SDK_INT >= 28) {
            root.put(pill("Use biometrics", SURFACE, BLUE, BLUE) { biometric({ unlock() }) }.apply { alpha = 1f }, 12)
        }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (locked() && flag("bio") && !prompted && Build.VERSION.SDK_INT >= 28) {
            prompted = true
            biometric({ unlock() })
        }
    }

    @RequiresApi(28)
    private fun biometric(success: () -> Unit, failure: () -> Unit = {}) {
        BiometricPrompt.Builder(this)
            .setTitle("Unlock PoolDrive")
            .setNegativeButton("Use password", mainExecutor) { _, _ -> failure() }
            .build()
            .authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = success()
                override fun onAuthenticationError(code: Int, text: CharSequence) {
                    Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
                    failure()
                }
            })
    }

    /** A picture from the provider, or the file type when there is none. */
    private fun thumbnail(pool: Pool, file: DriveFile, radius: Int = 8): View {
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = shape(TRACK, radius)
            clipToOutline = true
        }
        val cached = thumbs.get(file.thumb)
        if (cached != null) image.setImageBitmap(cached)
        else if (file.thumb.isNotEmpty()) lifecycleScope.launch {
            try {
                val token = if (pool.provider == "google") silentToken(this@MainActivity, pool.email) else null
                val bitmap = withContext(Dispatchers.IO) {
                    val c = java.net.URL(file.thumb).openConnection()
                    if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
                    c.getInputStream().use { BitmapFactory.decodeStream(it) }
                } ?: return@launch
                thumbs.put(file.thumb, bitmap)
                image.setImageBitmap(bitmap)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the plain box.
            }
        }
        if (file.thumb.isNotEmpty()) return image
        return label(file.name.substringAfterLast('.', "file").take(4).uppercase(), 12f, GREY, true).apply {
            gravity = Gravity.CENTER
            background = shape(TRACK, radius)
        }
    }

    // ---- dialogs ----

    private fun ask(title: String, start: String, done: (String) -> Unit) {
        val input = EditText(this).apply { setText(start); setSingleLine() }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty() && value != start) done(value)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirm(text: String, yes: String, done: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(text)
            .setPositiveButton(yes) { _, _ -> done() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pathTitle(path: String) = if (path.isEmpty()) "All files" else path.replace("/", " / ")

    private fun join(parent: String, name: String): String {
        val clean = name.replace('/', '-')
        return if (parent.isEmpty()) clean else "$parent/$clean"
    }

    private suspend fun createFolder(path: String) {
        check(path !in Store.folders(this)) { "That folder already exists." }
        Store.change(this) { it.getJSONArray("folders").put(path) }
    }

    private fun newFolder() {
        val parent = folder
        ask("New folder", "") { name -> job("Creating folder…") { createFolder(join(parent, name)) } }
    }

    /**
     * Browses one level at a time. With [from] set (moving), it starts inside that folder,
     * "Other location" leads outside it, and [from] itself is not offered again.
     */
    private fun pickFolder(at: String, from: String? = null, done: (String) -> Unit) {
        val children = Store.folders(this).filter { Store.parent(it) == at && it != from }
        val up = when {
            at.isEmpty() -> emptyList()
            at == from -> listOf("↗  Other location")
            else -> listOf("⬅  Back")
        }
        val rows = up + children.map { "📁  " + it.substringAfterLast('/') }
        val dialog = AlertDialog.Builder(this)
            .setTitle("${if (from == null) "Upload to" else "Move to"}: ${pathTitle(at)}")
            .setItems(rows.toTypedArray()) { _, i ->
                pickFolder(if (i < up.size) Store.parent(at) else children[i - up.size], from, done)
            }
            .setNeutralButton("New folder") { _, _ ->
                ask("New folder", "") { name ->
                    lifecycleScope.launch {
                        val path = join(at, name)
                        try {
                            createFolder(path)
                            render()
                            pickFolder(path, from, done)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Toast.makeText(this@MainActivity, e.message ?: "Could not create the folder.", Toast.LENGTH_LONG).show()
                            pickFolder(at, from, done)
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
        // The files are already in [from], so there is nothing to do there.
        if (at != from) dialog.setPositiveButton(if (from == null) "Upload here" else "Move here") { _, _ -> done(at) }
        dialog.show()
    }

    private fun folderMenu(name: String) {
        AlertDialog.Builder(this)
            .setTitle(pathTitle(name))
            .setItems(arrayOf("Rename", "Delete folder, keep files", "Delete folder and its files")) { _, which ->
                when (which) {
                    0 -> ask("Rename folder", name.substringAfterLast('/')) { renameFolder(name, join(Store.parent(name), it)) }
                    1 -> confirm("Delete the folder $name? Its files and subfolders' files move up one level.", "Delete") { deleteFolder(name, false) }
                    else -> confirm("Delete $name, its subfolders and every file in them?", "Delete") { deleteFolder(name, true) }
                }
            }
            .show()
    }

    private fun renameFolder(old: String, new: String): Unit = job("Renaming…") {
        check(new !in Store.folders(this)) { "That folder already exists." }
        Store.change(this) { config ->
            fun moved(path: String) = if (Store.within(path, old)) new + path.removePrefix(old) else path
            val names = Store.strings(config.getJSONArray("folders")).map { moved(it) }
            config.put("folders", JSONArray(names))
            val where = config.getJSONObject("where")
            where.keys().asSequence().toList().forEach { where.put(it, moved(where.getString(it))) }
        }
        val edit = prefs().edit()
        for ((key, value) in prefs().all) {
            val path = key.removePrefix("view:")
            if (path != key && value is Int && Store.within(path, old)) {
                edit.remove(key).putInt("view:" + new + path.removePrefix(old), value)
            }
        }
        edit.apply()
    }

    private fun deleteFolder(name: String, withFiles: Boolean): Unit = job("Deleting…") {
        if (withFiles) {
            // Refresh first so files added from another phone are included.
            refresh()
            val inside = files.filter { (pool, file) -> Store.within(Store.folderOf(this, pool.key(file)), name) }
            check(pools().all { it in quotas }) { "Reconnect all accounts before deleting a folder's files." }
            for ((pool, file) in inside) {
                Cloud.delete(this, pool, file)
                files.remove(pool to file)
            }
        }
        Store.change(this) { config ->
            val parent = Store.parent(name)
            val kept = Store.strings(config.getJSONArray("folders")).filterNot { Store.within(it, name) }
            config.put("folders", JSONArray(if (parent.isEmpty()) kept else (kept + parent).distinct()))
            val where = config.getJSONObject("where")
            where.keys().asSequence().toList().forEach {
                if (Store.within(where.getString(it), name)) {
                    if (parent.isEmpty()) where.remove(it) else where.put(it, parent)
                }
            }
        }
        if (withFiles) refresh()
    }

    private fun fileMenu(pool: Pool, file: DriveFile) {
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(arrayOf("Open", "Details", "Download", "Share public link", "Stop sharing", "Rename", "Move to folder", "Delete")) { _, which ->
                when (which) {
                    0 -> openFile(pool, file)
                    1 -> showDetails(listOf(pool to file))
                    2 -> download(listOf(pool to file))
                    3 -> share(listOf(pool to file))
                    4 -> job("Stopping sharing…") {
                        Cloud.unshare(this, pool, file)
                        message = "${file.name}: public link turned off."
                    }
                    5 -> ask("Rename file", file.name) { renameFile(pool, file, it) }
                    6 -> move(listOf(pool to file))
                    else -> confirm("Delete ${file.name}?", "Delete") {
                        job("Deleting…") {
                            Cloud.delete(this, pool, file)
                            Store.change(this) { it.getJSONObject("where").remove(pool.key(file)) }
                            refresh()
                        }
                    }
                }
            }
            .show()
    }

    private fun renameFile(pool: Pool, file: DriveFile, name: String): Unit = job("Renaming…") {
        val id = Cloud.rename(this, pool, file, name)
        val old = pool.key(file)
        val inFolder = Store.folderOf(this, old)
        if (id != file.id && inFolder.isNotEmpty()) Store.change(this) {
            val where = it.getJSONObject("where")
            where.remove(old)
            where.put("${pool.provider}|${pool.email}|$id", inFolder)
        }
        refresh()
    }

    private fun move(list: List<Pair<Pool, DriveFile>>) {
        if (list.isEmpty()) return
        pickFolder(folder, folder) { target ->
            selecting = false
            selected.clear()
            job("Moving…") {
                Store.change(this) {
                    val where = it.getJSONObject("where")
                    for ((pool, file) in list) {
                        if (target.isEmpty()) where.remove(pool.key(file)) else where.put(pool.key(file), target)
                    }
                }
                message = "Moved ${list.size} file(s) to ${pathTitle(target)}."
            }
        }
    }

    private fun confirmRemove(pool: Pool): Unit = confirm("Remove ${pool.email} from PoolDrive? Its files stay in ${pool.title}.", "Remove") {
        job("Removing…") {
            OAuth.remove(this, pool)
            Store.change(this) { config ->
                if (pool.provider == "google") {
                    config.put("google", JSONArray(Store.strings(config.getJSONArray("google")) - pool.email))
                } else {
                    config.getJSONObject("koofr").remove(pool.email)
                }
            }
            refresh()
        }
    }

    private fun confirmSignOut(): Unit = confirm(
        "Sign out? This phone forgets the account list. The saved copy and your files stay.", "Sign out"
    ) {
        Store.signOut(this)
        job("Signing out…") { refresh() }
    }

    private fun pickGoogle(forSync: Boolean) {
        signingIn = forSync
        chooser.launch(AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"), null, null, null, null))
    }

    private fun connect(email: String, forSync: Boolean): Unit = job("Connecting $email…") {
        try {
            consentFor(email, if (forSync || email == Store.login(this)) SYNC_SCOPES else FILE_SCOPES)
            if (forSync) Store.signIn(this, email)
            else Store.change(this) {
                val names = Store.strings(it.getJSONArray("google"))
                if (email !in names) it.getJSONArray("google").put(email)
            }
            screen = Screen.HOME
            refresh()
            if (Pool("google", email) !in quotas) reconnectHelp(email, forSync, message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reconnectHelp(email, forSync, e.message ?: e.toString())
            throw e
        }
    }

    private fun reconnectHelp(email: String, forSync: Boolean, reason: String) {
        AlertDialog.Builder(this)
            .setTitle("Can't connect $email")
            .setMessage("Add this Google account to this phone (or sign in to it again), then tap Try again.\n\n${shortMessage(reason)}")
            .setPositiveButton("Add account") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Gmail", email))
                Toast.makeText(this, "Email copied. Long-press to paste.", Toast.LENGTH_LONG).show()
                startActivity(Intent(android.provider.Settings.ACTION_ADD_ACCOUNT)
                    .putExtra(android.provider.Settings.EXTRA_ACCOUNT_TYPES, arrayOf("com.google")))
            }
            .setNeutralButton("Try again") { _, _ -> if (!busy) connect(email, forSync) }
            .setNegativeButton("Close", null)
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
                    Store.change(this@MainActivity) { it.getJSONObject("koofr").put(user, pass) }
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
                // An upload may have finished while this task was running.
                if (refreshNeeded) uploadsChanged()
            }
        }
    }

    /** Shows Google's consent screen if this account has not allowed these scopes yet. */
    private suspend fun consentFor(email: String, scopes: List<String>) {
        val client = Identity.getAuthorizationClient(this)
        try {
            var result = suspendCancellableCoroutine { cont ->
                client.authorize(authRequest(email, scopes))
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resumeWithException(it) }
            }
            if (result.hasResolution()) {
                val waiting = CompletableDeferred<ActivityResult>()
                consent = waiting
                consentScreen.launch(IntentSenderRequest.Builder(result.pendingIntent!!.intentSender).build())
                // Read the result even when "cancelled", because it carries Google's error code.
                val data = waiting.await().data ?: error("Google sign-in closed without an answer. $SETUP_HINT")
                result = client.getAuthorizationResultFromIntent(data)
            }
            if (result.accessToken == null) error("Google returned no access token. $SETUP_HINT")
        } catch (e: ApiException) {
            error("Google sign-in failed (code ${e.statusCode}: ${e.status.statusMessage}). $SETUP_HINT")
        }
    }

    private suspend fun refresh() {
        refreshNeeded = false
        val problems = mutableListOf<String>()
        try {
            Store.pull(this)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problems += "Sync: ${e.message}"
        }
        quotas.clear()
        files.clear()
        for (pool in pools()) {
            try {
                quotas[pool] = Cloud.quota(this, pool)
                files.addAll(Cloud.files(this, pool).map { pool to it })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problems += "${pool.email}: ${e.message}"
            }
        }
        message = problems.joinToString("\n")
    }

    companion object {
        private const val DETAILS = 0
        private const val THUMBS = 1
        private const val GRID = 2
        private var unlocked = false
        private var leftAt = 0L
        private var prompted = false
        private val thumbs = android.util.LruCache<String, android.graphics.Bitmap>(100)
        private const val SETUP_HINT =
            "Check the Google Cloud setup: Android client with this package name and signing SHA-1, " +
                "and this Gmail added as a test user."
    }
}
