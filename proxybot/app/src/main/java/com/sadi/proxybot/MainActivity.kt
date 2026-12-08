package com.sadi.proxybot

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.webkit.ProxyConfig as WebProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.database.*
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private val dbUrl = "https://proxybot-662af-default-rtdb.asia-southeast1.firebasedatabase.app/"
    private lateinit var webView: WebView
    private lateinit var linksContainer: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var tvCurrentAccount: TextView
    private lateinit var etProxy: EditText
    private lateinit var btnProxyToggle: Button
    private lateinit var prefs: SharedPreferences
    private val proxyBridge = LocalProxyBridge(8899)
    private var isProxyConnected = false
    private var statusText: String = ""
    private val autoFillHandler = Handler(Looper.getMainLooper())
    private var autoFillTask: Runnable? = null
    // True while the user is inside a signup flow (a registration page
    // was seen and no login has completed since), so later steps of the
    // same flow (number / password / confirm-code pages) still fill.
    private var inSignupFlow = false
    private lateinit var btnBotStart: Button
    private var isBotRunning = false
    private val botHandler = Handler(Looper.getMainLooper())
    private var botRunnable: Runnable? = null
    private var dobNextClicks = 0
    private var botStepCooldownUntil = 0L
    private var botLastAction = ""
    private var botRepeatCount = 0
    private var currentFirstName = ""
    private var currentLastName = ""
    private var currentAge = 23
    private var currentGender = "Female"

    companion object {
        private const val PREFS_NAME = "proxybot"
        private const val KEY_PROXY = "saved_proxy"
        private const val FACEBOOK_URL = "https://m.facebook.com"
        // Backup of the saved proxy in the user's Documents folder, so the
        // proxy survives even a system-level Clear Data (which wipes
        // SharedPreferences). See backupProxyToFile/restoreProxyFromBackup.
        private const val BACKUP_DIR = "Documents/MSS"
        private const val BACKUP_FILE = "proxy.txt"
        // Saved Facebook accounts (number|password|otp lines) and the
        // logins captured after a successful login (uid|password|cookie).
        private const val KEY_ACCOUNTS = "accounts"
        private const val KEY_PASSWORDS = "passwords"
        private const val KEY_SELECTED_ACCOUNT = "selected_account"
        private const val KEY_SAVED_LOGINS = "saved_logins"
        private const val ACCOUNTS_DIR = "Download/MSS"
        private const val ACCOUNTS_FILE = "accounts.txt"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // No google-services.json is bundled: initialise Firebase programmatically
        // with the project's Realtime Database URL. applicationId/apiKey are
        // placeholder values; only the database URL is used by this app.
        if (FirebaseApp.getApps(this).isEmpty()) {
            val options = FirebaseOptions.Builder()
                .setApplicationId("1:000000000000:android:0000000000000000")
                .setApiKey("AIzaSy-PLACEHOLDER")
                .setDatabaseUrl(dbUrl)
                .build()
            FirebaseApp.initializeApp(this, options)
        }

        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        linksContainer = findViewById(R.id.linksContainer)
        tvStatus = findViewById(R.id.tvStatus)
        etProxy = findViewById(R.id.etProxy)
        btnProxyToggle = findViewById(R.id.btnProxyToggle)
        val btnRefresh: Button = findViewById(R.id.btnRefresh)
        val btnFacebook: Button = findViewById(R.id.btnFacebook)
        val spinnerProtocol: Spinner = findViewById(R.id.spinnerProtocol)
        val btnCopyUid: Button = findViewById(R.id.btnCopyUid)
        val btnCopyCookie: Button = findViewById(R.id.btnCopyCookie)
        val btnClearData: Button = findViewById(R.id.btnClearData)
        val btnAccounts: Button = findViewById(R.id.btnAccounts)
        tvCurrentAccount = findViewById(R.id.tvCurrentAccount)
        btnBotStart = findViewById(R.id.btnBotStart)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val protocols = arrayOf("HTTP", "SOCKS5")
        spinnerProtocol.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, protocols)

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        // Hardware rendering: pages draw faster. DOM storage stays on and
        // the cache mode stays at its default, so pages are never stale.
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }

            // Visible loading feedback: every page load (including Refresh /
            // Facebook taps, which reload the same page) briefly shows
            // "Loading…" in the status line, then restores the last status.
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                tvStatus.text = "Loading…"
                // A new page started: stop the previous page's auto-fill polling.
                autoFillTask?.let { autoFillHandler.removeCallbacks(it) }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                tvStatus.text = statusText
                // If a Facebook login just completed, save uid|password|cookie.
                saveLoginIfNeeded()
                // Fully automatic fill from the selected account (no tapping).
                autoFill()
            }
        }

        // Restore the saved proxy (Clear All never deletes this). If the
        // prefs are empty (e.g. after a system-level Clear Data), restore
        // from the Documents/MSS/proxy.txt backup instead.
        var savedProxy = prefs.getString(KEY_PROXY, "") ?: ""
        if (savedProxy.isBlank()) {
            val restored = restoreProxyFromBackup()
            if (!restored.isNullOrBlank()) {
                savedProxy = restored
                prefs.edit().putString(KEY_PROXY, restored).apply()
            }
        }
        etProxy.setText(savedProxy)
        etProxy.doAfterTextChanged { text ->
            saveProxy(text?.toString().orEmpty())
        }
        setStatus("Not connected")
        updateCurrentAccountLabel()

        btnAccounts.setOnClickListener { showAccountsPopup() }
        btnBotStart.setOnClickListener {
            if (!isBotRunning) startAutomationBot() else stopAutomationBot("Bot stopped")
        }

        // Facebook loads directly on launch, as in the original app.
        webView.loadUrl(FACEBOOK_URL)

        btnProxyToggle.setOnClickListener {
            if (!isProxyConnected) {
                val parsed = parseProxy(etProxy.text.toString(), spinnerProtocol.selectedItem.toString())
                if (parsed == null) {
                    toast("Invalid format! Use ip:port:user:pass or ip:port")
                    return@setOnClickListener
                }
                saveProxy(etProxy.text.toString())
                proxyBridge.start(parsed)
                // Apply the WebView proxy first, then load Facebook.
                applyWebViewProxy(true) {
                    runOnUiThread { webView.loadUrl(FACEBOOK_URL) }
                }
                isProxyConnected = true
                btnProxyToggle.text = "Disconnect"
                btnProxyToggle.setBackgroundResource(R.drawable.btn_red)
                setStatus("Connected")
                toast("Proxy Connected (${parsed.protocol})")
                // Fetch the public IP in the background (best-effort only).
                // A failed fetch must NOT block connecting or loading Facebook.
                Thread {
                    val ip = fetchPublicIpViaBridge()
                    if (!ip.isNullOrEmpty()) {
                        runOnUiThread {
                            if (isProxyConnected) setStatus("Connected • IP: $ip")
                        }
                    }
                }.start()
            } else {
                proxyBridge.stop()
                applyWebViewProxy(false)
                isProxyConnected = false
                btnProxyToggle.text = "Connect"
                btnProxyToggle.setBackgroundResource(R.drawable.btn_cyan)
                setStatus("Not connected")
                webView.loadUrl(FACEBOOK_URL)
                toast("Proxy Disconnected")
            }
        }

        btnRefresh.setOnClickListener {
            toast("Reload hocche…")
            webView.reload()
        }

        btnFacebook.setOnClickListener {
            toast("Facebook khulche…")
            inSignupFlow = false
            webView.loadUrl(FACEBOOK_URL)
        }

        btnCopyUid.setOnClickListener {
            val cookies = getFacebookCookies()
            val uid = extractUid(cookies)
            if (uid != null) {
                copyToClipboard("FB_UID", uid)
                toast("UID Copied: $uid")
            } else {
                toast("UID not found! Please log in to Facebook first.")
            }
        }

        btnCopyCookie.setOnClickListener {
            val cookies = getFacebookCookies()
            if (!cookies.isNullOrEmpty() && cookies.contains("c_user=")) {
                copyToClipboard("FB_COOKIE", cookies)
                toast("Full Cookie Copied!")
            } else {
                toast("No active FB session cookie found!")
            }
        }

        btnClearData.setOnClickListener {
            clearWebViewSessionData()
            toast("Facebook data cleared — proxy thik ache")
        }

        listenToFirebaseLinks()
    }

    private fun setStatus(text: String) {
        statusText = text
        tvStatus.text = text
    }

    // ---- Public IP through the local bridge (best-effort) ----

    private fun fetchPublicIpViaBridge(): String? {
        // Give the local bridge a moment to start listening.
        val deadline = System.currentTimeMillis() + 1500
        var bridgeUp = false
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket("127.0.0.1", 8899).close()
                bridgeUp = true
                break
            } catch (_: Exception) {
                Thread.sleep(50)
            }
        }
        if (!bridgeUp) return null
        return try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 8899))
            val conn = URL("https://api.ipify.org").openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.requestMethod = "GET"
            if (conn.responseCode != 200) return null
            conn.inputStream.bufferedReader().use { it.readText().trim() }.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    // ---- Proxy persistence ----

    private fun saveProxy(value: String) {
        prefs.edit().putString(KEY_PROXY, value).apply()
        backupProxyToFile(value)
    }

    // ---- Proxy backup (survives even a system-level Clear Data) ----

    // NOTE: the backup file holds the proxy credentials in plain text.
    // It lives in the user's own Documents/MSS folder so the proxy can be
    // restored after Settings -> Apps -> Clear Data wipes SharedPreferences.
    // All of this is best-effort only and must never crash the app or block
    // launch — if MediaStore is unavailable, the app just works from
    // SharedPreferences as before.
    private fun backupProxyToFile(value: String) {
        try {
            if (value.isBlank()) {
                deleteProxyBackup()
                return
            }
            val existing = findBackupUri()
            val uri = existing ?: contentResolver.insert(
                MediaStore.Files.getContentUri("external"),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, BACKUP_FILE)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, BACKUP_DIR)
                }
            ) ?: return
            contentResolver.openOutputStream(uri, "w")?.use { out ->
                out.write(value.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: Exception) {
            // Backup is best-effort only; SharedPreferences stays the source of truth.
        }
    }

    private fun restoreProxyFromBackup(): String? {
        return try {
            val uri = findBackupUri() ?: return null
            contentResolver.openInputStream(uri)?.use { input ->
                input.bufferedReader(Charsets.UTF_8).readText().trim()
            }?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private fun deleteProxyBackup() {
        try {
            findBackupUri()?.let { contentResolver.delete(it, null, null) }
        } catch (_: Exception) {
        }
    }

    private fun findBackupUri(): Uri? {
        val collection = MediaStore.Files.getContentUri("external")
        // RELATIVE_PATH is stored with a trailing slash ("Documents/MSS/").
        // The second attempt (name only) is a fallback for devices where the
        // RELATIVE_PATH column is unavailable (API < 29).
        val attempts = listOf(
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?" to
                arrayOf(BACKUP_FILE, "$BACKUP_DIR/"),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?" to
                arrayOf(BACKUP_FILE)
        )
        for ((selection, args) in attempts) {
            try {
                contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    selection, args, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        return Uri.withAppendedPath(collection, cursor.getLong(0).toString())
                    }
                }
            } catch (_: Exception) {
                // Fall through to the next attempt.
            }
        }
        return null
    }

    // ---- Accounts: bulk paste (number|otp), positional passwords,
    //      autofill, save after login, download ----
    // All account data stays on the user's own phone; nothing is sent
    // anywhere. The bulk paste holds ONLY number|otp lines. Passwords live
    // in a separate positional list: line N password belongs to line N
    // account, so the two lists must stay in the same order.

    // One Facebook account from the number|otp paste.
    private data class Account(val number: String, val otp: String) {
        fun toLine(): String = "$number|$otp"
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Parses one pasted line. Paste format is ONLY number|otp
     * (one account per line). Extra fields are ignored.
     */
    private fun parsePastedLine(line: String): Account? {
        val parts = line.split("|").map { it.trim() }
        if (parts.isEmpty() || parts[0].isEmpty()) return null
        return Account(number = parts[0], otp = parts.getOrNull(1) ?: "")
    }

    /** Parses one stored line (format written by Account.toLine()). */
    private fun parseStoredLine(line: String): Account? {
        val parts = line.split("|")
        if (parts.isEmpty() || parts[0].isBlank()) return null
        return Account(number = parts[0].trim(), otp = parts.getOrNull(1)?.trim() ?: "")
    }

    private fun loadAccounts(): MutableList<Account> {
        val raw = prefs.getString(KEY_ACCOUNTS, "") ?: ""
        return raw.lines().mapNotNull { parseStoredLine(it) }.toMutableList()
    }

    private fun saveAccounts(list: List<Account>) {
        prefs.edit().putString(KEY_ACCOUNTS, list.joinToString("\n") { it.toLine() }).apply()
    }

    /** Password lines, positional: index N belongs to account N. */
    private fun loadPasswords(): MutableList<String> {
        val raw = prefs.getString(KEY_PASSWORDS, "") ?: ""
        if (raw.isEmpty()) return mutableListOf()
        val lines = raw.lines().toMutableList()
        while (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
        return lines
    }

    private fun savePasswords(list: List<String>) {
        prefs.edit().putString(KEY_PASSWORDS, list.joinToString("\n")).apply()
    }

    private fun getSelectedAccount(): Account? {
        val idx = prefs.getInt(KEY_SELECTED_ACCOUNT, -1)
        val list = loadAccounts()
        return if (idx in list.indices) list[idx] else null
    }

    /** Uses the saved password for every account/number. */
    private fun passwordForSelected(): String {
        return loadPasswords().firstOrNull { it.isNotBlank() } ?: ""
    }

    private fun maskNumber(number: String): String {
        if (number.length <= 5) return number
        return number.take(3) + "x".repeat(number.length - 5) + number.takeLast(2)
    }

    private fun updateCurrentAccountLabel() {
        val acc = getSelectedAccount()
        tvCurrentAccount.text = if (acc != null) "Account: ${maskNumber(acc.number)}"
        else "Kono account select kora nai"
    }

    // Popup with two tabs at the top — "number|otp" and "password".
    // Only one editor is visible at a time; the two tab buttons always
    // stay visible. Below the editors: the account list, the three Fill
    // buttons and Download.
    private fun showAccountsPopup() {
        val accounts = loadAccounts()
        val passwords = loadPasswords()
        var selectedIdx = prefs.getInt(KEY_SELECTED_ACCOUNT, -1)
        if (selectedIdx !in accounts.indices) selectedIdx = -1

        lateinit var dialog: AlertDialog

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }

        // ---- Top: the two tab buttons (always visible) ----
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnTabNumber = Button(this).apply {
            text = "number|otp"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        val btnTabPass = Button(this).apply {
            text = "password"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        tabRow.addView(
            btnTabNumber,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4) }
        )
        tabRow.addView(
            btnTabPass,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4) }
        )
        root.addView(
            tabRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        // ---- Editor 1: number|otp ----
        val editorNumber = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val etPasteNumber = EditText(this).apply {
            hint = "number|otp — ek line-e ekta account"
            minLines = 3
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setText(accounts.joinToString("\n") { it.toLine() })
        }
        val btnSaveNumber = Button(this).apply {
            text = "Save"
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setBackgroundResource(R.drawable.btn_cyan)
        }
        editorNumber.addView(
            etPasteNumber,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        editorNumber.addView(
            btnSaveNumber,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        )
        root.addView(
            editorNumber,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        )

        // ---- Editor 2: passwords (positional — line N is account N's) ----
        val editorPass = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val etPasswords = EditText(this).apply {
            hint = "Password — ek line-e ekta, line N password line N account-er"
            minLines = 3
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 13f
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setText(passwords.joinToString("\n"))
        }
        val btnSavePass = Button(this).apply {
            text = "Save"
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setBackgroundResource(R.drawable.btn_cyan)
        }
        editorPass.addView(
            etPasswords,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        editorPass.addView(
            btnSavePass,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        )
        root.addView(
            editorPass,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        )

        // Tab switching: only one editor visible at a time.
        fun showTab(which: String) {
            val numberActive = which == "number"
            editorNumber.visibility = if (numberActive) View.VISIBLE else View.GONE
            editorPass.visibility = if (numberActive) View.GONE else View.VISIBLE
            btnTabNumber.setBackgroundResource(if (numberActive) R.drawable.btn_cyan else R.drawable.btn_dark)
            btnTabNumber.setTextColor(if (numberActive) Color.BLACK else Color.WHITE)
            btnTabPass.setBackgroundResource(if (numberActive) R.drawable.btn_dark else R.drawable.btn_cyan)
            btnTabPass.setTextColor(if (numberActive) Color.WHITE else Color.BLACK)
        }
        btnTabNumber.setOnClickListener { showTab("number") }
        btnTabPass.setOnClickListener { showTab("password") }
        showTab("number")

        // ---- Account list ----
        fun displayFor(i: Int): String {
            val a = accounts[i]
            var s = maskNumber(a.number) + " ••••"
            if (a.otp.isNotEmpty()) s += " +OTP"
            if (passwords.getOrNull(i).isNullOrEmpty().not()) s += " 🔑"
            return s
        }
        val displayList = accounts.indices.map { displayFor(it) }.toMutableList()
        var adapterRef: ArrayAdapter<String>? = null
        val refreshList: () -> Unit = {
            val fresh = loadAccounts()
            val freshPw = loadPasswords()
            accounts.clear()
            accounts.addAll(fresh)
            passwords.clear()
            passwords.addAll(freshPw)
            displayList.clear()
            displayList.addAll(fresh.indices.map { displayFor(it) })
            if (selectedIdx !in fresh.indices) {
                selectedIdx = -1
                prefs.edit().putInt(KEY_SELECTED_ACCOUNT, -1).apply()
            }
            adapterRef?.notifyDataSetChanged()
            updateCurrentAccountLabel()
        }
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, displayList) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                val tv = v.findViewById<TextView>(android.R.id.text1)
                tv.setTextColor(if (position == selectedIdx) Color.BLACK else Color.WHITE)
                v.setBackgroundColor(
                    if (position == selectedIdx) Color.parseColor("#00F0FF") else Color.TRANSPARENT
                )
                return v
            }
        }
        adapterRef = adapter
        val listView = ListView(this).apply {
            this.adapter = adapter
            dividerHeight = 0
        }
        root.addView(
            listView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(160)).apply { topMargin = dp(8) }
        )

        btnSaveNumber.setOnClickListener {
            var added = 0
            var updated = 0
            for (raw in etPasteNumber.text.toString().lines()) {
                val acc = parsePastedLine(raw) ?: continue
                val existingIdx = accounts.indexOfFirst { it.number == acc.number }
                if (existingIdx >= 0) {
                    accounts[existingIdx] = acc
                    updated++
                } else {
                    accounts.add(acc)
                    added++
                }
            }
            if (added == 0 && updated == 0) {
                toast("Kono valid account pelam na")
            } else {
                saveAccounts(accounts)
                refreshList()
                etPasteNumber.setText(accounts.joinToString("\n") { it.toLine() })
                toast("$added ti account save holo" + if (updated > 0) " ($updated ti update)" else "")
            }
        }

        btnSavePass.setOnClickListener {
            val lines = etPasswords.text.toString().lines().toMutableList()
            while (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.size - 1)
            savePasswords(lines)
            refreshList()
            toast("Password save holo")
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            selectedIdx = position
            prefs.edit().putInt(KEY_SELECTED_ACCOUNT, position).apply()
            adapter.notifyDataSetChanged()
            updateCurrentAccountLabel()
            toast("Account select holo: ${maskNumber(accounts[position].number)}")
        }

        // Long-press deletes the account AND the password on the same line,
        // so the two lists stay aligned.
        listView.setOnItemLongClickListener { _, _, position, _ ->
            val removed = accounts.removeAt(position)
            if (position < passwords.size) passwords.removeAt(position)
            saveAccounts(accounts)
            savePasswords(passwords)
            if (selectedIdx == position) {
                selectedIdx = -1
                prefs.edit().putInt(KEY_SELECTED_ACCOUNT, -1).apply()
            } else if (selectedIdx > position) {
                selectedIdx--
                prefs.edit().putInt(KEY_SELECTED_ACCOUNT, selectedIdx).apply()
            }
            displayList.clear()
            displayList.addAll(accounts.indices.map { displayFor(it) })
            adapter.notifyDataSetChanged()
            updateCurrentAccountLabel()
            toast("Account delete holo: ${maskNumber(removed.number)}")
            true
        }

        // ---- Download + Close row ----
        val bottomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnDownload = Button(this).apply {
            text = "⬇ Download"
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.btn_blue)
            setOnClickListener { downloadSavedLogins() }
        }
        val btnClose = Button(this).apply {
            text = "Close"
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.btn_dark)
            setOnClickListener { dialog.dismiss() }
        }
        bottomRow.addView(
            btnDownload,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4) }
        )
        bottomRow.addView(
            btnClose,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4) }
        )
        root.addView(
            bottomRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        )

        dialog = AlertDialog.Builder(this)
            .setTitle("Accounts")
            .setView(root)
            .setCancelable(true)
            .create()
        dialog.show()
    }

    // Fully automatic fill — SIGNUP PAGES ONLY. After every page load,
    // the page is classified first: fill only when it is a registration
    // page (URL has reg/signup/create/r.php, or firstname/lastname
    // inputs, or the page is a later step of a signup flow that already
    // started). NEVER fill on a login page (URL has "login", or the page
    // shows the login form: email + password + a "Log in" button).
    // No tapping needed. Never overwrites a field she already typed in.
    // Only runs when an account is selected. Toasts once per field per page.
    private fun autoFill() {
        val account = getSelectedAccount() ?: return
        val password = passwordForSelected()
        val want = mutableListOf<String>()
        if (account.number.isNotEmpty()) want.add("number")
        if (password.isNotEmpty()) want.add("password")
        if (account.otp.isNotEmpty()) want.add("otp")
        if (want.isEmpty()) return
        val pageUrl = webView.url
        val url = (pageUrl ?: "").lowercase()
        // URL decides first (cheap, no JS needed).
        if ("login" in url) {
            inSignupFlow = false
            return
        }
        if ("reg" in url || "signup" in url || "create" in url || "r.php" in url) {
            inSignupFlow = true
            startAutoFillPolling(account, password, want)
            return
        }
        // Otherwise ask the page itself: signup form, login form, or neither.
        webView.evaluateJavascript(CLASSIFY_PAGE_JS) { result ->
            // Page changed while the probe was running: let the new page's
            // own onPageFinished classify again instead.
            if (webView.url != pageUrl) return@evaluateJavascript
            when (result?.trim()?.trim('"')) {
                "signup" -> {
                    inSignupFlow = true
                    startAutoFillPolling(account, password, want)
                }
                "login" -> inSignupFlow = false
                // "unknown": a later step of a signup flow already in
                // progress (number / password / confirm-code pages) still
                // fills; anywhere else stays untouched.
                else -> if (inSignupFlow) startAutoFillPolling(account, password, want)
            }
        }
    }

    // Signup form vs login form vs anything else. The signup steps are
    // recognised by their own words/inputs, because their URLs carry no
    // reg/signup marker and they have no firstname/lastname inputs:
    // "What's your mobile number?" / input[name="mobile_number"],
    // "Create a password", "To confirm your account…" (5-digit code).
    // The wording is signup-specific on purpose: the login 2FA page also
    // asks for a code, but it never says "confirm your account", so it
    // is never mistaken for signup and the login page still fills nothing.
    private val CLASSIFY_PAGE_JS = """
        (function(){
          var txt = document.body ? document.body.innerText : '';
          if(document.querySelector('input[name="firstname"], input[name="lastname"]')) return 'signup';
          if(document.querySelector('input[name="mobile_number"]')) return 'signup';
          if(/what's your mobile number/i.test(txt)) return 'signup';
          if(/create a password/i.test(txt)) return 'signup';
          if(/confirm your account/i.test(txt)) return 'signup';
          var pw = document.querySelector('input[type="password"]');
          var em = document.querySelector('input[name="email"], input[type="tel"], input[autocomplete="username"]');
          if(pw && em && /log in/i.test(txt)) return 'login';
          return 'unknown';
        })()
    """.trimIndent()

    // Polls for visible EMPTY target fields and fills them. Runs the FULL
    // ~10s window (12 passes x 800ms) — it must NOT stop after passes
    // that find nothing: on slow pages Facebook's React renders the
    // fields only after a few seconds, and stopping early was the bug
    // that left the signup fields empty. It stops early only once every
    // kind we have a value for has actually been filled. The signup flow
    // is a React SPA, so steps can change the URL without a page load:
    // a URL change to a non-login page just restarts the window for the
    // new step instead of killing the polling. A login URL stops it.
    // If the full window ends and a signup page still filled nothing,
    // one diagnostic toast says so, so the user can report the page.
    private fun startAutoFillPolling(account: Account, password: String, want: List<String>) {
        autoFillTask?.let { autoFillHandler.removeCallbacks(it) }
        var pageUrl = webView.url
        val filled = mutableSetOf<String>()
        var attempts = 0
        var diagnosed = false
        val task = object : Runnable {
            override fun run() {
                val currentUrl = webView.url
                if (currentUrl != pageUrl) {
                    // SPA step change: keep polling for the new step,
                    // unless we landed on a login page.
                    if (currentUrl != null && "login" in currentUrl.lowercase()) {
                        inSignupFlow = false
                        return
                    }
                    pageUrl = currentUrl
                    attempts = 0
                }
                attempts++
                webView.evaluateJavascript(buildAutoFillJs(account.number, password, account.otp)) { result ->
                    if (webView.url != pageUrl) return@evaluateJavascript
                    // Result format: "number,password|pending" — kinds filled
                    // in this pass, and how many target fields are still
                    // empty on the page.
                    val parts = (result?.trim()?.trim('"') ?: "").split("|")
                    val done = parts.getOrNull(0)?.split(",")?.filter { it.isNotEmpty() } ?: emptyList()
                    for (kind in done) {
                        if (filled.add(kind)) {
                            toast(
                                when (kind) {
                                    "number" -> "Number auto-fill holo"
                                    "password" -> "Password auto-fill holo"
                                    else -> "OTP auto-fill holo"
                                }
                            )
                        }
                    }
                    if (filled.containsAll(want)) return@evaluateJavascript
                    if (attempts < 12) {
                        autoFillHandler.postDelayed(this, 800)
                    } else if (!diagnosed && filled.isEmpty() && inSignupFlow && getSelectedAccount() != null) {
                        diagnosed = true
                        toast("Auto-fill: field pelam na")
                    }
                }
            }
        }
        autoFillTask = task
        autoFillHandler.post(task)
    }

    // One JS pass: classify each visible input EXACTLY ONCE (OTP first,
    // then password, then number) and fill only the matching value, so a
    // value can never land in the wrong field. No generic fallback: an
    // input that matches no class is left alone. OTP digits are
    // distributed across single-character boxes in order. Fields that
    // already have a value are never touched. Returns the kinds it
    // filled plus how many target fields are still empty, e.g.
    // "number,password|1". The caller runs the full ~10s polling window
    // and stops early only once every wanted kind is filled.
    private fun buildAutoFillJs(number: String, password: String, otp: String): String {
        val num = if (number.isEmpty()) "null" else JSONObject.quote(number)
        val pass = if (password.isEmpty()) "null" else JSONObject.quote(password)
        val otpVal = if (otp.isEmpty()) "null" else JSONObject.quote(otp)
        return """
            (function(){
              function setVal(el,v){
                var d = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value');
                d.set.call(el,v);
                el.dispatchEvent(new Event('input',{bubbles:true}));
                el.dispatchEvent(new Event('change',{bubbles:true}));
                return true;
              }
              function vis(el){
                if(!el) return false;
                var r = el.getBoundingClientRect();
                if(r.width<=0 || r.height<=0) return false;
                // offsetParent is null for position:fixed elements (the
                // signup form renders in a fixed overlay), so it must not
                // decide visibility — computed style does.
                var cs = window.getComputedStyle(el);
                return cs.display!=='none' && cs.visibility!=='hidden';
              }
              function hay(el){
                return ((el.name||'')+' '+(el.id||'')+' '+(el.placeholder||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.getAttribute('autocomplete')||'')).toLowerCase();
              }
              function isEmpty(el){ return (el.value||'').trim()===''; }
              function isOtpField(i){
                var h = hay(i);
                if(h.indexOf('otp')>=0 || h.indexOf('code')>=0 || h.indexOf('approvals')>=0 || h.indexOf('confirmation')>=0 || h.indexOf('one-time-code')>=0) return true;
                var im=(i.inputMode||'').toLowerCase(), ml=i.getAttribute('maxlength');
                if((im==='numeric' || im==='tel') && ml && parseInt(ml)>=4 && parseInt(ml)<=8) return true;
                if(ml && parseInt(ml)===1) return true;
                return false;
              }
              function isPassField(i){
                return (i.type||'').toLowerCase()==='password' || (i.name||'').toLowerCase()==='pass';
              }
              function isNumField(i){
                var t=(i.type||'').toLowerCase(), n=(i.name||'').toLowerCase(), a=(i.getAttribute('autocomplete')||'').toLowerCase(), p=(i.placeholder||'').toLowerCase(), im=(i.inputMode||'').toLowerCase(), h=hay(i);
                return t==='tel' || im==='tel' || n==='email' || n==='mobile_number' || n.indexOf('email')>=0 || n.indexOf('phone')>=0 || n.indexOf('mobile')>=0 || a.indexOf('username')>=0 || a.indexOf('tel')>=0 || p.indexOf('mobile')>=0 || p.indexOf('email')>=0 || p.indexOf('number')>=0 || p.indexOf('phone')>=0 || h.indexOf('mobile number')>=0;
              }
              var filled = [];
              var inputs = Array.prototype.slice.call(document.querySelectorAll('input')).filter(vis);
              var num = $num;
              var pass = $pass;
              var otp = $otpVal;
              var otpEls = [], passEls = [], numEls = [];
              inputs.forEach(function(i){
                if(isOtpField(i)) otpEls.push(i);
                else if(isPassField(i)) passEls.push(i);
                else if(isNumField(i)) numEls.push(i);
              });
              if(otp && otpEls.length>0){
                var singles = otpEls.filter(function(i){ var ml=i.getAttribute('maxlength'); return ml && parseInt(ml)===1; });
                if(singles.length>1){
                  var digits = otp.replace(/\D/g,'').split('');
                  if(singles.every(isEmpty)){
                    for(var k=0;k<singles.length && k<digits.length;k++){ setVal(singles[k], digits[k]); }
                    filled.push('otp');
                  }
                } else if(isEmpty(otpEls[0])){ setVal(otpEls[0], otp); filled.push('otp'); }
              }
              if(pass && passEls.length>0 && isEmpty(passEls[0])){ setVal(passEls[0], pass); filled.push('password'); }
              if(num && numEls.length>0 && isEmpty(numEls[0])){ setVal(numEls[0], num); filled.push('number'); }
              // How many target fields are still empty (for early stop):
              // only kinds we actually have a value for count.
              var pending = 0;
              if(num){ numEls.forEach(function(i){ if(isEmpty(i)) pending++; }); }
              if(pass){ passEls.forEach(function(i){ if(isEmpty(i)) pending++; }); }
              if(otp){
                var s2 = otpEls.filter(function(i){ var ml=i.getAttribute('maxlength'); return ml && parseInt(ml)===1; });
                if(s2.length>1){ s2.forEach(function(i){ if(isEmpty(i)) pending++; }); }
                else if(otpEls.length>0 && isEmpty(otpEls[0])) pending++;
              }
              return filled.join(',') + '|' + pending;
            })()
        """.trimIndent()
    }

    // After a page finishes loading, if the Facebook cookie shows a
    // logged-in user (c_user) and an account is selected, save one line
    // uid|password|cookie (password from the positional password list).
    // Same uid is never saved twice. Silent otherwise.
    // SUCCESS also consumes the used account: its number|otp line and the
    // password on the same line are deleted right away, so the same
    // credentials are never reused. Nothing is deleted when autofill
    // merely fills a field, or when a login fails.
    private fun saveLoginIfNeeded() {
        try {
            val cookies = getFacebookCookies() ?: return
            val uid = extractUid(cookies) ?: return
            val selectedIdx = prefs.getInt(KEY_SELECTED_ACCOUNT, -1)
            if (selectedIdx < 0) return
            val accounts = loadAccounts()
            if (selectedIdx !in accounts.indices) return
            val saved = prefs.getString(KEY_SAVED_LOGINS, "") ?: ""
            val lines = saved.lines().filter { it.isNotBlank() }
            if (lines.any { it.startsWith("$uid|") }) return
            val line = "$uid|${passwordForSelected()}|$cookies"
            val updated = (lines + line).joinToString("\n")
            prefs.edit().putString(KEY_SAVED_LOGINS, updated).apply()
            inSignupFlow = false
            // Consume the used number while keeping the saved password for remaining numbers.
            accounts.removeAt(selectedIdx)
            saveAccounts(accounts)
            prefs.edit().putInt(KEY_SELECTED_ACCOUNT, -1).apply()
            updateCurrentAccountLabel()
            toast("Saved: $uid | pass | cookie")
            if (isBotRunning) {
                onBotAccountSuccess(uid)
            }
        } catch (_: Exception) {
            // Saving must never break page loading.
        }
    }

    // Exports the saved uid|password|cookie lines to
    // Downloads/MSS/accounts.txt. Best-effort; never crashes.
    private fun downloadSavedLogins() {
        val saved = prefs.getString(KEY_SAVED_LOGINS, "") ?: ""
        if (saved.isBlank()) {
            toast("Ekhono kono login save hoy nai")
            return
        }
        try {
            val collection = MediaStore.Files.getContentUri("external")
            val uri = findMediaFile(ACCOUNTS_DIR, ACCOUNTS_FILE) ?: contentResolver.insert(
                collection,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, ACCOUNTS_FILE)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, ACCOUNTS_DIR)
                }
            ) ?: run {
                toast("Download fail holo")
                return
            }
            contentResolver.openOutputStream(uri, "w")?.use { out ->
                out.write(saved.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            toast("Download hoyeche: Downloads/MSS/accounts.txt")
        } catch (_: Exception) {
            toast("Download fail holo")
        }
    }

    private fun findMediaFile(relativePath: String, displayName: String): Uri? {
        val collection = MediaStore.Files.getContentUri("external")
        val attempts = listOf(
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?" to
                arrayOf(displayName, "$relativePath/"),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=?" to arrayOf(displayName)
        )
        for ((selection, args) in attempts) {
            try {
                contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    selection, args, null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        return Uri.withAppendedPath(collection, cursor.getLong(0).toString())
                    }
                }
            } catch (_: Exception) {
                // Fall through to the next attempt.
            }
        }
        return null
    }

    // ---- Firebase quick links (unchanged) ----

    private fun listenToFirebaseLinks() {
        val dbRef = FirebaseDatabase.getInstance(dbUrl).getReference("quick_links")
        dbRef.addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                linksContainer.removeAllViews()
                for (child in snapshot.children) {
                    val name = child.child("name").getValue(String::class.java) ?: continue
                    val url = child.child("url").getValue(String::class.java) ?: continue

                    val chipBtn = Button(this@MainActivity).apply {
                        text = name
                        setTextColor(Color.WHITE)
                        setBackgroundColor(Color.parseColor("#1E293B"))
                        textSize = 13f
                        val params = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        params.setMargins(0, 0, 12, 0)
                        layoutParams = params
                        setOnClickListener { webView.loadUrl(url) }
                    }
                    linksContainer.addView(chipBtn)
                }
            }

            override fun onCancelled(error: DatabaseError) {
                toast("Firebase Error: ${error.message}")
            }
        })
    }

    private fun applyWebViewProxy(enable: Boolean, onDone: (() -> Unit)? = null) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            toast("Proxy override not supported on this WebView")
            onDone?.invoke()
            return
        }
        val executor = Executors.newSingleThreadExecutor()
        if (enable) {
            val proxyConfig = WebProxyConfig.Builder()
                .addProxyRule("127.0.0.1:8899")
                .build()
            ProxyController.getInstance().setProxyOverride(proxyConfig, executor) {
                onDone?.invoke()
            }
        } else {
            ProxyController.getInstance().clearProxyOverride(executor) {
                onDone?.invoke()
            }
        }
    }

    private fun getFacebookCookies(): String? {
        val cm = CookieManager.getInstance()
        val mCookies = cm.getCookie("https://m.facebook.com") ?: ""
        val wwwCookies = cm.getCookie("https://www.facebook.com") ?: ""
        return if (mCookies.contains("c_user=")) mCookies else wwwCookies
    }

    private fun extractUid(cookieString: String?): String? {
        if (cookieString.isNullOrEmpty()) return null
        return Regex("""c_user=(\d+)""").find(cookieString)?.groupValues?.get(1)
    }

    private fun parseProxy(raw: String, defaultProtocol: String): ProxyConfig? {
        var input = raw.trim()
        if (input.isEmpty()) return null
        var proto = defaultProtocol
        if (input.contains("://")) {
            val split = input.split("://", limit = 2)
            proto = split[0].uppercase()
            input = split[1]
        }
        val parts = input.split(":")
        return when (parts.size) {
            2 -> ProxyConfig(proto, parts[0], parts[1].toIntOrNull() ?: return null)
            4 -> ProxyConfig(proto, parts[0], parts[1].toIntOrNull() ?: return null, parts[2], parts[3])
            else -> null
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        autoFillHandler.removeCallbacksAndMessages(null)
        botHandler.removeCallbacksAndMessages(null)
        proxyBridge.stop()
        super.onDestroy()
    }

    // =========================================================================
    // FULL AUTOMATION BOT ENGINE (Video flow + instant cookie capture + anti-ban)
    // =========================================================================

    private val FIRST_NAMES = listOf(
        "Nusrat", "Sadia", "Jannatul", "Farhana", "Sumaiya", "Tanjina",
        "Mitu", "Riya", "Ayesha", "Maliha", "Tasnim", "Nabila", "Samira", "Sharmin",
        "Nahid", "Tanvir", "Rafi", "Mehedi", "Sabbir", "Nayeem"
    )
    private val LAST_NAMES = listOf(
        "Akter", "Islam", "Rahman", "Khatun", "Sultana", "Begum",
        "Jahan", "Chowdhury", "Ahmed", "Hossain", "Siddika", "Ferdous", "Habib"
    )

    private var waitingForSmsScreenSince = 0L
    private var smsOptionClickedAt = 0L
    private var smsContinueClickedAt = 0L
    private var otpSubmittedAt = 0L
    private var cookieCapturedForCurrent = false

    private fun clearWebViewSessionData() {
        val cm = CookieManager.getInstance()
        cm.removeAllCookies(null)
        cm.flush()
        webView.clearCache(true)
        webView.clearHistory()
        webView.clearFormData()
        WebStorage.getInstance().deleteAllData()
        inSignupFlow = false
        dobNextClicks = 0
        botLastAction = ""
        botRepeatCount = 0
        waitingForSmsScreenSince = 0L
        smsOptionClickedAt = 0L
        smsContinueClickedAt = 0L
        otpSubmittedAt = 0L
        cookieCapturedForCurrent = false
        webView.loadUrl(FACEBOOK_URL)
    }

    private fun generateRandomIdentity() {
        currentFirstName = FIRST_NAMES.random()
        currentLastName = LAST_NAMES.random()
        currentAge = (22..32).random()
        currentGender = "Female"
    }

    private fun ensureAccountSelected(): Boolean {
        if (getSelectedAccount() != null) return true
        val accounts = loadAccounts()
        if (accounts.isEmpty()) return false
        prefs.edit().putInt(KEY_SELECTED_ACCOUNT, 0).apply()
        updateCurrentAccountLabel()
        return true
    }

    private fun resolvePasswordForCurrent(): String {
        return passwordForSelected()
    }

    private fun startAutomationBot() {
        if (!ensureAccountSelected()) {
            toast("Age Accounts theke number|otp set korun!")
            return
        }
        val pass = resolvePasswordForCurrent()
        if (pass.isBlank()) {
            toast("Password set kora nai! Password box-e password likhe save korun")
            return
        }
        isBotRunning = true
        inSignupFlow = true
        dobNextClicks = 0
        botLastAction = ""
        botRepeatCount = 0
        waitingForSmsScreenSince = 0L
        smsOptionClickedAt = 0L
        smsContinueClickedAt = 0L
        otpSubmittedAt = 0L
        cookieCapturedForCurrent = false
        botStepCooldownUntil = System.currentTimeMillis() + 1200L
        generateRandomIdentity()
        btnBotStart.text = "⏹ Stop"
        btnBotStart.setBackgroundResource(R.drawable.btn_red)
        setStatus("Bot running (video flow) • $currentFirstName $currentLastName")
        toast("Automation Start holo")
        scheduleNextBotTick(1200L)
    }

    private fun stopAutomationBot(reason: String) {
        isBotRunning = false
        waitingForSmsScreenSince = 0L
        smsOptionClickedAt = 0L
        smsContinueClickedAt = 0L
        otpSubmittedAt = 0L
        cookieCapturedForCurrent = false
        botRunnable?.let { botHandler.removeCallbacks(it) }
        btnBotStart.text = "▶ Start"
        btnBotStart.setBackgroundResource(R.drawable.btn_cyan)
        setStatus(if (isProxyConnected) "Connected • $reason" else reason)
        toast(reason)
    }

    private fun onBotAccountSuccess(uid: String) {
        if (cookieCapturedForCurrent) return
        cookieCapturedForCurrent = true
        botRunnable?.let { botHandler.removeCallbacks(it) }
        waitingForSmsScreenSince = 0L
        smsOptionClickedAt = 0L
        smsContinueClickedAt = 0L
        otpSubmittedAt = 0L
        setStatus("Cookie & Login saved! UID: $uid • Next number...")
        botHandler.postDelayed({
            if (!isBotRunning) return@postDelayed
            clearWebViewSessionData()
            if (ensureAccountSelected() && resolvePasswordForCurrent().isNotBlank()) {
                generateRandomIdentity()
                botStepCooldownUntil = System.currentTimeMillis() + 3000L
                setStatus("Next number • $currentFirstName $currentLastName")
                scheduleNextBotTick(3000L)
            } else {
                stopAutomationBot("Sob number complete! Download theke save korun")
            }
        }, 2500L)
    }

    private fun onBotAccountFailedOrBanned(reason: String = "Error/Fail") {
        // If cookie is already present, save it right away instead of treating as fail
        val cookies = getFacebookCookies()
        val uid = extractUid(cookies)
        if (uid != null) {
            saveLoginIfNeeded()
            return
        }
        // After OTP submit, wait up to 60s for login/cookie before giving up
        if (otpSubmittedAt > 0L && (System.currentTimeMillis() - otpSubmittedAt) < 60000L) {
            setStatus("OTP submitted • Waiting for login & cookie...")
            scheduleNextBotTick(1000L)
            return
        }
        botRunnable?.let { botHandler.removeCallbacks(it) }
        waitingForSmsScreenSince = 0L
        smsOptionClickedAt = 0L
        smsContinueClickedAt = 0L
        otpSubmittedAt = 0L
        cookieCapturedForCurrent = false
        toast("$reason! Data clear kore notun number diye start hocche...")
        val idx = prefs.getInt(KEY_SELECTED_ACCOUNT, -1)
        val accounts = loadAccounts()
        if (idx in accounts.indices) {
            accounts.removeAt(idx)
            saveAccounts(accounts)
            val nextIdx = if (accounts.isNotEmpty()) 0 else -1
            prefs.edit().putInt(KEY_SELECTED_ACCOUNT, nextIdx).apply()
            updateCurrentAccountLabel()
        }
        clearWebViewSessionData()
        if (ensureAccountSelected() && resolvePasswordForCurrent().isNotBlank()) {
            generateRandomIdentity()
            botStepCooldownUntil = System.currentTimeMillis() + 3500L
            setStatus("Cleared & restarting with new number • $currentFirstName $currentLastName")
            scheduleNextBotTick(3500L)
        } else {
            stopAutomationBot("Data cleared • R kono new number baki nai")
        }
    }

    private fun scheduleNextBotTick(delayMs: Long) {
        botRunnable?.let { botHandler.removeCallbacks(it) }
        val r = Runnable { runBotStep() }
        botRunnable = r
        botHandler.postDelayed(r, delayMs)
    }

    private fun runBotStep() {
        if (!isBotRunning) return
        val now = System.currentTimeMillis()

        // Priority 1: Check c_user cookie immediately so UID & full cookie are captured as soon as login happens
        val cookies = getFacebookCookies()
        val uid = extractUid(cookies)
        if (uid != null) {
            saveLoginIfNeeded()
            return
        }

        if (now < botStepCooldownUntil) {
            val pollDelay = if (otpSubmittedAt > 0L) 800L else (botStepCooldownUntil - now + 200L)
            scheduleNextBotTick(pollDelay)
            return
        }

        // After clicking "I agree", wait up to 35s for SMS option screen
        if (waitingForSmsScreenSince > 0L && (now - waitingForSmsScreenSince) > 35000L && otpSubmittedAt == 0L && smsContinueClickedAt == 0L) {
            onBotAccountFailedOrBanned("SMS page aseni (timeout)")
            return
        }

        val acc = getSelectedAccount()
        val pass = resolvePasswordForCurrent()
        if (acc == null || pass.isBlank()) {
            stopAutomationBot("Number ba password ses hoye geche")
            return
        }

        val js = buildBotStepJs(
            firstName = currentFirstName,
            lastName = currentLastName,
            age = currentAge.toString(),
            gender = currentGender,
            number = acc.number,
            password = pass,
            otp = acc.otp,
            smsOptionClickedAt = smsOptionClickedAt,
            smsContinueClickedAt = smsContinueClickedAt,
            otpSubmittedAt = otpSubmittedAt,
            nowMs = now
        )

        webView.evaluateJavascript(js) { raw ->
            if (!isBotRunning) return@evaluateJavascript
            val action = raw?.trim()?.trim('"') ?: "WAIT"

            // Check cookie again right after JS step
            val cNow = getFacebookCookies()
            val uNow = extractUid(cNow)
            if (uNow != null) {
                saveLoginIfNeeded()
                return@evaluateJavascript
            }

            val nonFatalStates = setOf(
                "WAIT", "WAIT_SMS_SCREEN", "WAIT_LOGIN", "WAIT_OTP_INPUT",
                "SELECT_SEND_SMS", "CLICK_SMS_CONTINUE",
                "FILL_OTP_AND_SUBMIT", "CLICK_CONFIRM_OR_NEXT"
            )

            if (action == botLastAction && action !in nonFatalStates) {
                botRepeatCount++
            } else {
                botLastAction = action
                botRepeatCount = 0
            }

            if (botRepeatCount > 18) {
                onBotAccountFailedOrBanned("Step repeat/fail")
                return@evaluateJavascript
            }

            // Human-like pacing matching the video (1.8s - 3.2s)
            val stepDelay = (1800L..3200L).random()

            when (action) {
                "BANNED", "ERROR_FAIL" -> onBotAccountFailedOrBanned("Error/Fail detected")
                "SELECT_SEND_SMS" -> {
                    waitingForSmsScreenSince = 0L
                    smsOptionClickedAt = System.currentTimeMillis()
                    setStatus("SMS screen: Clicked 2nd option 'Send code via SMS'")
                    botStepCooldownUntil = System.currentTimeMillis() + 1500L
                    scheduleNextBotTick(1500L)
                }
                "CLICK_SMS_CONTINUE" -> {
                    waitingForSmsScreenSince = 0L
                    smsContinueClickedAt = System.currentTimeMillis()
                    setStatus("SMS screen: Clicked 'Continue' • Waiting OTP...")
                    botStepCooldownUntil = System.currentTimeMillis() + 2200L
                    scheduleNextBotTick(2200L)
                }
                "FILL_OTP_AND_SUBMIT" -> {
                    waitingForSmsScreenSince = 0L
                    smsOptionClickedAt = 0L
                    smsContinueClickedAt = 0L
                    otpSubmittedAt = System.currentTimeMillis()
                    setStatus("OTP filled & clicked Next • Capturing cookie...")
                    botStepCooldownUntil = System.currentTimeMillis() + 1200L
                    scheduleNextBotTick(1000L)
                }
                "CLICK_CONFIRM_OR_NEXT" -> {
                    if (otpSubmittedAt == 0L) otpSubmittedAt = System.currentTimeMillis()
                    setStatus("Clicked Next/Confirm • Capturing cookie...")
                    botStepCooldownUntil = System.currentTimeMillis() + 1200L
                    scheduleNextBotTick(1000L)
                }
                "WAIT_OTP_INPUT" -> {
                    setStatus("OTP screen active • Waiting OTP...")
                    scheduleNextBotTick(1200L)
                }
                "WAIT_LOGIN" -> {
                    setStatus("Waiting for login & cookie...")
                    scheduleNextBotTick(900L)
                }
                "CLICK_CREATE_ACCOUNT" -> {
                    inSignupFlow = true
                    dobNextClicks = 0
                    waitingForSmsScreenSince = 0L
                    smsOptionClickedAt = 0L
                    smsContinueClickedAt = 0L
                    otpSubmittedAt = 0L
                    setStatus("Step 1: Create new account")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "CLICK_GET_STARTED" -> {
                    setStatus("Step 2: Get Started")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "FILL_NAME_NEXT" -> {
                    setStatus("Step 3: Name ($currentFirstName $currentLastName)")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "CLICK_DOB_NEXT" -> {
                    dobNextClicks++
                    setStatus("Step 4: DOB / Age Next")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "FILL_AGE_NEXT" -> {
                    setStatus("Step 5: Age ($currentAge)")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "CLICK_POPUP_OK" -> {
                    setStatus("Step 6: Popup OK")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "SELECT_GENDER_NEXT" -> {
                    setStatus("Step 7: Gender ($currentGender)")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "FILL_NUMBER_NEXT" -> {
                    setStatus("Step 8: Mobile Number")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "FILL_PASSWORD_NEXT" -> {
                    setStatus("Step 9: Password")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "CLICK_NOT_NOW" -> {
                    setStatus("Step 10: Save login info -> Not now")
                    botStepCooldownUntil = System.currentTimeMillis() + stepDelay
                    scheduleNextBotTick(stepDelay)
                }
                "CLICK_I_AGREE" -> {
                    waitingForSmsScreenSince = System.currentTimeMillis()
                    smsOptionClickedAt = 0L
                    smsContinueClickedAt = 0L
                    otpSubmittedAt = 0L
                    setStatus("Step 11: I agree -> Waiting SMS screen")
                    botStepCooldownUntil = System.currentTimeMillis() + 2200L
                    scheduleNextBotTick(2200L)
                }
                else -> {
                    if (otpSubmittedAt > 0L) {
                        setStatus("Waiting for login & cookie...")
                        scheduleNextBotTick(900L)
                    } else if (smsContinueClickedAt > 0L) {
                        setStatus("Waiting for OTP screen...")
                        scheduleNextBotTick(1200L)
                    } else if (waitingForSmsScreenSince > 0L) {
                        val elapsedSec = ((System.currentTimeMillis() - waitingForSmsScreenSince) / 1000L).coerceAtLeast(0L)
                        setStatus("Waiting SMS screen... (${elapsedSec}s/35s)")
                        scheduleNextBotTick(1400L)
                    } else {
                        scheduleNextBotTick(1400L)
                    }
                }
            }
        }
    }

    private fun buildBotStepJs(
        firstName: String,
        lastName: String,
        age: String,
        gender: String,
        number: String,
        password: String,
        otp: String,
        smsOptionClickedAt: Long,
        smsContinueClickedAt: Long,
        otpSubmittedAt: Long,
        nowMs: Long
    ): String {
        val fnQ = JSONObject.quote(firstName)
        val lnQ = JSONObject.quote(lastName)
        val ageQ = JSONObject.quote(age)
        val genQ = JSONObject.quote(gender)
        val numQ = JSONObject.quote(number)
        val passQ = JSONObject.quote(password)
        val otpQ = JSONObject.quote(otp)

        return """
            (function(){
              function vis(el){
                if(!el) return false;
                var r = el.getBoundingClientRect();
                if(r.width<=0 || r.height<=0) return false;
                var cs = window.getComputedStyle(el);
                return cs.display!=='none' && cs.visibility!=='hidden';
              }
              function setVal(el, v){
                el.focus();
                var d = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
                if(d && d.set) d.set.call(el, v); else el.value = v;
                el.dispatchEvent(new Event('input', {bubbles:true}));
                el.dispatchEvent(new Event('change', {bubbles:true}));
                el.dispatchEvent(new KeyboardEvent('keyup', {bubbles:true}));
              }
              function clickAt(x, y){
                var target = document.elementFromPoint(x, y);
                if(!target) return false;
                var chain = [];
                var cur = target;
                for(var k=0; k<4 && cur; k++){ chain.push(cur); cur = cur.parentElement; }
                chain.forEach(function(node){
                  ['pointerdown','mousedown','mouseup','click'].forEach(function(ev){
                    node.dispatchEvent(new MouseEvent(ev, {bubbles:true, cancelable:true, view:window, clientX:x, clientY:y}));
                  });
                });
                if(typeof target.click === 'function') target.click();
                return true;
              }
              function humanClick(el){
                if(!el) return false;
                var r = el.getBoundingClientRect();
                if(r.width<=0 || r.height<=0) return false;
                var cx = r.left + r.width/2, cy = r.top + r.height/2;
                clickAt(cx, cy);
                if(typeof el.click === 'function') el.click();
                return true;
              }
              function findClickableByText(patterns){
                var nodes = Array.prototype.slice.call(document.querySelectorAll('button, a, div[role="button"], span[role="button"], input[type="submit"], input[type="button"], div, span, label'));
                for(var p=0; p<patterns.length; p++){
                  var rx = patterns[p];
                  for(var i=0; i<nodes.length; i++){
                    var el = nodes[i];
                    if(!vis(el)) continue;
                    var tag = el.tagName.toLowerCase();
                    var role = (el.getAttribute('role')||'').toLowerCase();
                    var isBtn = (tag==='button' || tag==='a' || tag==='input' || tag==='label' || role==='button' || el.onclick);
                    if(!isBtn) continue;
                    var t = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim();
                    if(t && t.length <= 80 && rx.test(t)) return el;
                  }
                  for(var j=0; j<nodes.length; j++){
                    var el2 = nodes[j];
                    if(!vis(el2)) continue;
                    if(el2.children.length > 5) continue;
                    var t2 = (el2.innerText || '').trim();
                    if(t2 && t2.length <= 80 && rx.test(t2)) return el2;
                  }
                }
                return null;
              }

              var bodyTxt = (document.body ? document.body.innerText : '') || '';
              var lowTxt = bodyTxt.toLowerCase();

              // 1. Confirm mobile number -> Click 2nd option ("Send code via SMS") then click "Continue"
              var isSmsConfirmScreen = /confirm your mobile number|choose how you want to confirm|send code via sms/i.test(lowTxt);
              if(isSmsConfirmScreen){
                var optAge = ($smsOptionClickedAt > 0) ? ($nowMs - $smsOptionClickedAt) : 999999;
                if(optAge > 1400){
                  var smsEl = findClickableByText([/send code via sms/i]);
                  if(smsEl){
                    var rSms = smsEl.getBoundingClientRect();
                    clickAt(rSms.left + Math.min(80, rSms.width * 0.25), rSms.top + rSms.height / 2);
                    var rRight = Math.max(rSms.left + rSms.width - 24, rSms.right - 24);
                    if(rRight > 0 && rRight < window.innerWidth) {
                      clickAt(rRight, rSms.top + rSms.height / 2);
                    }
                    return 'SELECT_SEND_SMS';
                  }
                }
                var contAge = ($smsContinueClickedAt > 0) ? ($nowMs - $smsContinueClickedAt) : 999999;
                if(optAge >= 900 && contAge > 2500){
                  var contSms = findClickableByText([/^continue$/i, /^next$/i]);
                  if(contSms){
                    humanClick(contSms);
                    return 'CLICK_SMS_CONTINUE';
                  }
                }
                return 'WAIT_LOGIN';
              }

              // If we already clicked Continue on SMS screen, wait for OTP screen
              if($smsContinueClickedAt > 0 && ($nowMs - $smsContinueClickedAt) < 25000){
                var inputsAfterSms = Array.prototype.slice.call(document.querySelectorAll('input')).filter(vis);
                var hasCodeField = inputsAfterSms.some(function(i){
                  var t = (i.type || 'text').toLowerCase();
                  return t === 'text' || t === 'number' || t === 'tel' || t === '';
                });
                if(!hasCodeField){
                  return 'WAIT_LOGIN';
                }
              }

              // 2. Enter the confirmation code (5-digit / 6-digit OTP) -> Fill OTP & click Next / Continue / Confirm
              var inputs = Array.prototype.slice.call(document.querySelectorAll('input')).filter(vis);
              var textInputs = inputs.filter(function(i){
                var t = (i.type || 'text').toLowerCase();
                return t === 'text' || t === 'number' || t === 'tel' || t === 'search' || t === '';
              });
              var isOtpScreen = /enter the confirmation code|enter the code|confirmation code|confirm your account|enter code|code we sent|we sent a code|sms code|5-digit|6-digit/i.test(lowTxt);
              var otpEls = inputs.filter(function(i){
                var h = ((i.name||'')+' '+(i.id||'')+' '+(i.placeholder||'')+' '+(i.getAttribute('aria-label')||'')+' '+(i.getAttribute('autocomplete')||'')).toLowerCase();
                var ml = i.getAttribute('maxlength');
                return h.indexOf('otp')>=0 || h.indexOf('code')>=0 || h.indexOf('confirmation')>=0 || (ml && parseInt(ml)===1) || (ml && parseInt(ml)>=4 && parseInt(ml)<=8);
              });
              if(otpEls.length === 0 && isOtpScreen && textInputs.length > 0){
                otpEls = textInputs;
              }

              if(otpEls.length > 0 || isOtpScreen){
                var otpVal = $otpQ;
                var filledNow = false;
                if(otpVal && otpEls.length > 0){
                  var singles = otpEls.filter(function(i){ return i.getAttribute('maxlength')==='1'; });
                  if(singles.length > 1){
                    var digits = otpVal.replace(/\D/g,'').split('');
                    for(var k=0; k<singles.length && k<digits.length; k++){
                      if((singles[k].value||'').trim() !== digits[k]){
                        setVal(singles[k], digits[k]);
                        filledNow = true;
                      }
                    }
                  } else if((otpEls[0].value||'').trim() !== otpVal.trim()){
                    setVal(otpEls[0], otpVal.trim());
                    filledNow = true;
                  }
                }
                if(filledNow){
                  return 'FILL_OTP_AND_SUBMIT';
                }
                var subAge = ($otpSubmittedAt > 0) ? ($nowMs - $otpSubmittedAt) : 999999;
                var cBtn = findClickableByText([/^next$/i, /^continue$/i, /^confirm$/i, /^verify$/i, /^submit$/i]);
                if(cBtn && subAge > 2500){
                  humanClick(cBtn);
                  return 'CLICK_CONFIRM_OR_NEXT';
                }
                if(!otpVal) return 'WAIT_OTP_INPUT';
                return 'WAIT_LOGIN';
              }

              // If OTP was already submitted, wait calmly for login / cookie
              if($otpSubmittedAt > 0){
                return 'WAIT_LOGIN';
              }

              // 0. True Ban / Checkpoint / Disabled detection (only before OTP submit)
              if(/account has been disabled|we suspended your account|your account has been locked|upload a photo of yourself|we need more information|temporarily blocked/i.test(lowTxt)){
                return 'BANNED';
              }

              // 3. "Agree to Facebook's terms and policies" -> "I agree"
              if(/agree to facebook's terms|by tapping i agree/i.test(lowTxt)){
                var agreeBtn0 = findClickableByText([/^i agree$/i]);
                if(agreeBtn0){
                  humanClick(agreeBtn0);
                  return 'CLICK_I_AGREE';
                }
              }

              // 4. Age / Date of birth popup OK ("You're setting your date of birth to ...")
              var okBtn = findClickableByText([/^ok$/i]);
              if(okBtn && (/setting your date of birth|old\?|years old|confirm.*age|correct\?/i.test(lowTxt) || document.querySelector('[role="dialog"], [aria-modal="true"]'))){
                humanClick(okBtn);
                return 'CLICK_POPUP_OK';
              }

              // 5. Save your login info -> Not now
              if(/save your login info/i.test(lowTxt)){
                var notNow = findClickableByText([/^not now$/i]);
                if(notNow){ humanClick(notNow); return 'CLICK_NOT_NOW'; }
              }

              // 6. Password screen
              var passEls = inputs.filter(function(i){ return (i.type||'').toLowerCase()==='password' || (i.name||'').toLowerCase()==='pass'; });
              if(passEls.length > 0 && /create a password|password/i.test(lowTxt) && !/log in/i.test(lowTxt)){
                var pVal = $passQ;
                if(pVal && !(passEls[0].value||'').trim()) setVal(passEls[0], pVal);
                var nBtn = findClickableByText([/^next$/i, /^continue$/i]);
                if(nBtn) setTimeout(function(){ humanClick(nBtn); }, 650);
                return 'FILL_PASSWORD_NEXT';
              }

              // 7. Mobile number screen
              var numEls = inputs.filter(function(i){
                var t=(i.type||'').toLowerCase(), n=(i.name||'').toLowerCase(), p=(i.placeholder||'').toLowerCase(), im=(i.inputMode||'').toLowerCase();
                return t==='tel' || im==='tel' || n==='mobile_number' || n==='reg_email__' || p.indexOf('mobile')>=0 || p.indexOf('phone')>=0;
              });
              if(numEls.length > 0 && /mobile number|what's your mobile/i.test(lowTxt)){
                var numVal = $numQ;
                if(numVal && !(numEls[0].value||'').trim()) setVal(numEls[0], numVal);
                var nBtn2 = findClickableByText([/^next$/i, /^continue$/i]);
                if(nBtn2) setTimeout(function(){ humanClick(nBtn2); }, 650);
                return 'FILL_NUMBER_NEXT';
              }

              // 8. Gender screen
              if(/what's your gender|select your gender/i.test(lowTxt)){
                var gTarget = $genQ;
                var gEl = findClickableByText([new RegExp('^' + gTarget + '$', 'i')]);
                if(gEl) humanClick(gEl);
                var nBtn3 = findClickableByText([/^next$/i]);
                if(nBtn3) setTimeout(function(){ humanClick(nBtn3); }, 650);
                return 'SELECT_GENDER_NEXT';
              }

              // 9. Age screen ("How old are you?")
              var ageEls = inputs.filter(function(i){
                var h = ((i.name||'')+' '+(i.id||'')+' '+(i.placeholder||'')+' '+(i.getAttribute('aria-label')||'')).toLowerCase();
                return h.indexOf('age')>=0 || ((i.type==='number' || i.inputMode==='numeric') && /how old are you|enter your age/i.test(lowTxt));
              });
              if(ageEls.length > 0 || /how old are you/i.test(lowTxt)){
                if(ageEls.length > 0 && !(ageEls[0].value||'').trim()){
                  setVal(ageEls[0], $ageQ);
                }
                var nBtn4 = findClickableByText([/^next$/i]);
                if(nBtn4) setTimeout(function(){ humanClick(nBtn4); }, 650);
                return 'FILL_AGE_NEXT';
              }

              // 10. Birthday / Date of birth screen -> Next
              if(/what's your birthday|what's your date of birth|date of birth|birthday/i.test(lowTxt)){
                var nBtn5 = findClickableByText([/^next$/i]);
                if(nBtn5){
                  humanClick(nBtn5);
                  return 'CLICK_DOB_NEXT';
                }
              }

              // 11. First name & Surname screen
              var fnEl = inputs.find(function(i){
                var h = ((i.name||'')+' '+(i.placeholder||'')+' '+(i.getAttribute('aria-label')||'')).toLowerCase();
                return h.indexOf('first')>=0 || i.name==='firstname';
              });
              var lnEl = inputs.find(function(i){
                var h = ((i.name||'')+' '+(i.placeholder||'')+' '+(i.getAttribute('aria-label')||'')).toLowerCase();
                return h.indexOf('last')>=0 || h.indexOf('surname')>=0 || i.name==='lastname';
              });
              if(fnEl || lnEl || /what's your name/i.test(lowTxt)){
                if(fnEl && !(fnEl.value||'').trim()) setVal(fnEl, $fnQ);
                if(lnEl && !(lnEl.value||'').trim()) setVal(lnEl, $lnQ);
                var nBtn6 = findClickableByText([/^next$/i]);
                if(nBtn6) setTimeout(function(){ humanClick(nBtn6); }, 700);
                return 'FILL_NAME_NEXT';
              }

              // 12. Get Started
              var gsBtn = findClickableByText([/^get started$/i]);
              if(gsBtn){
                humanClick(gsBtn);
                return 'CLICK_GET_STARTED';
              }

              // 13. Create new account
              var createBtn = findClickableByText([/create new account/i, /create an account/i]);
              if(createBtn){
                humanClick(createBtn);
                return 'CLICK_CREATE_ACCOUNT';
              }

              return 'WAIT';
            })()
        """.trimIndent()
    }

}
