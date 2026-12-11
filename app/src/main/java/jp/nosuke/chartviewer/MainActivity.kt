package jp.nosuke.chartviewer

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private inner class Tab(val state: TabState, val chip: TextView) {
        lateinit var web: WebView
        var loaded = false
        /** このタブ内で progress.js が動いているフレームへの返信口 */
        val proxies = mutableListOf<JavaScriptReplyProxy>()
    }

    private lateinit var store: Store
    private lateinit var prefs: AppPrefs
    private lateinit var sync: SyncManager

    private lateinit var outer: FrameLayout
    private lateinit var root: LinearLayout
    private lateinit var tabStrip: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var addTabChip: TextView
    private lateinit var backButton: TextView
    private lateinit var forwardButton: TextView
    private lateinit var penButton: TextView
    private lateinit var pinButton: TextView
    private lateinit var drawBarScroll: HorizontalScrollView
    private lateinit var pinBar: LinearLayout
    private lateinit var loadingBar: ProgressBar
    private lateinit var webContainer: FrameLayout
    private lateinit var drawing: DrawingView
    private lateinit var lockOverlay: FrameLayout

    private val tabs = mutableListOf<Tab>()
    private var current = 0
    private var inkKey = ""
    private var lastTabsSignature = ""
    private var locked = false
    private var suppressLockOnce = false
    private var lastPullAt = 0L
    private var lastSyncMessage = ""
    private var pinMode = false
    private var lastPinMaterial = ""
    private var lastPinNumber = ""
    private var dumpResults: JSONArray? = null
    private val progressJs by lazy { assets.open("progress.js").bufferedReader().use { it.readText() } }

    private val toolbarColor = 0xFF1E4FA3.toInt()

    private fun Int.dp() = (this * resources.displayMetrics.density).toInt()

    private val createSyncFile =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) attachSyncFile(uri, restore = false)
        }
    private val openSyncFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) attachSyncFile(uri, restore = true)
        }

    // =====================================================================
    // ライフサイクル
    // =====================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        prefs = AppPrefs(this)
        store = Store(this).also { it.load() }
        sync = SyncManager(this, store, prefs)
        store.onChanged = { sync.scheduleUpload() }
        sync.onStatus = { lastSyncMessage = it }
        sync.onMerged = { changed ->
            if ("settings" in changed) applySettings()
            if ("ink" in changed) loadInkForCurrent()
            if ("problems" in changed || "pins" in changed) broadcastProgress()
        }
        sync.register()

        // §5.1 Cookie の永続化
        CookieManager.getInstance().setAcceptCookie(true)
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

        buildUi()
        restoreTabs()
        applySettings()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        locked = prefs.appLock
        updateLockOverlay()
    }

    override fun onStart() {
        super.onStart()
        if (locked) authenticate()
    }

    override fun onResume() {
        super.onResume()
        tabs.forEach { it.web.onResume() }
        val now = System.currentTimeMillis()
        if (sync.enabled && now - lastPullAt > 60_000) {
            lastPullAt = now
            sync.syncNow()
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        persistTabs()
        tabs.forEach { it.web.onPause() }
        sync.flushIfDirty()
    }

    override fun onStop() {
        super.onStop()
        if (prefs.appLock && !suppressLockOnce) {
            locked = true
            updateLockOverlay()
        }
        suppressLockOnce = false
    }

    override fun onDestroy() {
        tabs.forEach { runCatching { it.web.destroy() } }
        super.onDestroy()
    }

    private fun handleBack() {
        if (drawing.editing) { setEditing(false); return }
        if (pinMode) { setPinMode(false); return }
        val w = tabs.getOrNull(current)?.web
        if (w != null && w.canGoBack()) w.goBack() else finish()
    }

    // =====================================================================
    // 画面の組み立て
    // =====================================================================

    private fun buildUi() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // ---- タブ列 ----
        tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        tabStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4.dp(), 0, 4.dp(), 0)
        }
        addTabChip = TextView(this).apply {
            text = "＋"
            contentDescription = "新しいタブ"
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(12.dp(), 2.dp(), 12.dp(), 2.dp())
            setBackgroundResource(selectableBg())
            setOnClickListener { newTab(HOME_URL, select = true, title = "本棚") }
        }
        tabStrip.addView(addTabChip)
        tabScroll.addView(tabStrip)

        // ---- ボタン列 ----
        backButton = toolButton("←", "戻る") { tabs.getOrNull(current)?.web?.let { if (it.canGoBack()) it.goBack() } }
        forwardButton = toolButton("→", "進む") { tabs.getOrNull(current)?.web?.let { if (it.canGoForward()) it.goForward() } }
        penButton = toolButton("✎", "書き込み") { setEditing(!drawing.editing) }
        pinButton = toolButton("◎", "進捗ボタンを置く") { setPinMode(!pinMode) }
        val more = toolButton("⋮", "メニュー") {}
        more.setOnClickListener { showMenu(it) }
        val actions = listOf(
            toolButton("☆", "ブックマークに追加") { addBookmarkDialog() },
            toolButton("≡", "ブックマーク一覧") { bookmarkListDialog() },
            pinButton, penButton, more,
        )

        // 幅が狭い端末（スマホ縦）はタブ列とボタン列を2段にする
        val narrow = resources.configuration.screenWidthDp < 600
        if (narrow) {
            val row1 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(toolbarColor)
            }
            row1.addView(tabScroll, LinearLayout.LayoutParams(0, 44.dp(), 1f))
            val row2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(toolbarColor)
            }
            row2.addView(backButton); row2.addView(forwardButton)
            row2.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            actions.forEach { row2.addView(it) }
            root.addView(row1); root.addView(row2)
        } else {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(toolbarColor)
            }
            row.addView(backButton); row.addView(forwardButton)
            row.addView(tabScroll, LinearLayout.LayoutParams(0, 48.dp(), 1f))
            actions.forEach { row.addView(it) }
            root.addView(row)
        }

        // ---- 書き込みバー ----
        val drawBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4.dp(), 0, 4.dp(), 0)
        }
        listOf("黒" to Color.BLACK, "赤" to Color.RED, "青" to 0xFF1565C0.toInt()).forEach { (label, color) ->
            drawBar.addView(barButton(label, color) {
                drawing.eraser = false; drawing.penColor = color; drawing.penWidthDp = 3f
                toast("ペン: $label")
            })
        }
        drawBar.addView(barButton("蛍光", 0xFFF9A825.toInt()) {
            drawing.eraser = false; drawing.penColor = 0x66FFEB3B; drawing.penWidthDp = 16f
            toast("蛍光ペン")
        })
        drawBar.addView(barButton("消しゴム") { drawing.eraser = true; toast("消しゴム（線に触れると消えます）") })
        drawBar.addView(barButton("戻す") { drawing.undo() })
        drawBar.addView(barButton("全消去") {
            AlertDialog.Builder(this).setMessage("このページの書き込みをすべて消しますか？")
                .setPositiveButton("消す") { _, _ -> drawing.clearAll() }
                .setNegativeButton("やめる", null).show()
        })
        drawBar.addView(barButton("完了") { setEditing(false) })
        drawBarScroll = HorizontalScrollView(this).apply {
            setBackgroundColor(0xFFECEFF1.toInt())
            visibility = View.GONE
            addView(drawBar)
        }
        root.addView(drawBarScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 44.dp()))

        // ---- 進捗ボタン設置バー ----
        pinBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFFFFF3C4.toInt())
            setPadding(12.dp(), 0, 4.dp(), 0)
            visibility = View.GONE
            addView(TextView(this@MainActivity).apply {
                text = "問題番号の近くをタップ → 進捗ボタンを設置"
                setTextColor(0xFF5D4300.toInt())
                textSize = 14f
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(barButton("完了") { setPinMode(false) })
        }
        root.addView(pinBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 44.dp()))

        loadingBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
        }
        root.addView(loadingBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 3.dp()))

        // ---- 本体（WebView ＋ 書き込みレイヤー） ----
        val content = FrameLayout(this)
        webContainer = FrameLayout(this)
        content.addView(webContainer, matchParent())
        drawing = DrawingView(this).apply {
            onChanged = { saveInk() }
            stylusOnly = store.getBool("stylusOnly")
        }
        content.addView(drawing, matchParent())
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- ロック画面（§7-5） ----
        lockOverlay = FrameLayout(this).apply {
            setBackgroundColor(toolbarColor)
            isClickable = true
            visibility = View.GONE
            addView(TextView(this@MainActivity).apply {
                text = "🔒\nタップしてロック解除"
                setTextColor(Color.WHITE)
                textSize = 20f
                gravity = Gravity.CENTER
            }, matchParent())
            setOnClickListener { authenticate() }
        }

        outer = FrameLayout(this)
        outer.addView(root, matchParent())
        outer.addView(lockOverlay, matchParent())
        setContentView(outer)

        // Android 15 以降は edge-to-edge 強制なので、システムバー・キーボード分の余白を自前で取る
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, max(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun matchParent() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
    )

    private fun selectableBg(): Int {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        return tv.resourceId
    }

    private fun toolButton(label: String, description: String, onClick: () -> Unit) =
        TextView(this).apply {
            text = label
            contentDescription = description
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
            minWidth = 42.dp()
            setPadding(8.dp(), 0, 8.dp(), 0)
            setBackgroundResource(selectableBg())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 44.dp())
            setOnClickListener { onClick() }
        }

    private fun barButton(label: String, color: Int = Color.DKGRAY, onClick: () -> Unit) =
        TextView(this).apply {
            text = label
            setTextColor(color)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(14.dp(), 0, 14.dp(), 0)
            setBackgroundResource(selectableBg())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 44.dp())
            setOnClickListener { onClick() }
        }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun updateNavButtons() {
        val w = tabs.getOrNull(current)?.web
        backButton.alpha = if (w?.canGoBack() == true) 1f else 0.35f
        forwardButton.alpha = if (w?.canGoForward() == true) 1f else 0.35f
    }

    // =====================================================================
    // タブ（§6）
    // =====================================================================

    private fun restoreTabs() {
        tabs.forEach { runCatching { it.web.destroy() }; tabStrip.removeView(it.chip) }
        tabs.clear()
        webContainer.removeAllViews()

        val states = store.tabs.filter { it.url.isNotBlank() }
            .ifEmpty { listOf(TabState(title = "本棚", url = HOME_URL)) }
        // 全タブを起動時に読み込んでおく（切り替えのたびに読み込み直さないため）
        states.forEach { s ->
            val t = addTab(s.copy())
            t.loaded = true
            t.web.loadUrl(t.state.url)
        }
        selectTab(store.activeTab.coerceIn(0, tabs.size - 1))
    }

    private fun addTab(state: TabState): Tab {
        val chip = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL
            compoundDrawablePadding = 6.dp()
            setPadding(8.dp(), 6.dp(), 12.dp(), 6.dp())
        }
        val tab = Tab(state, chip)
        tab.web = createWebView(tab)
        // 一番下に入れる（今見ているタブを隠さない）。selectTab で最前面に出す
        webContainer.addView(tab.web, 0, matchParent())
        chip.setOnClickListener { selectTab(tabs.indexOf(tab)) }
        chip.setOnLongClickListener { tabMenu(tab, it); true }
        // 「＋」の手前に入れる
        tabStrip.addView(chip, tabStrip.indexOfChild(addTabChip), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = 4.dp() })
        tabs += tab
        refreshChip(tab)
        return tab
    }

    /** タブのファビコン: 青チャート／サクシード／それ以外（本棚） */
    private fun faviconFor(state: TabState): Int {
        val s = state.title + " " + state.url
        return when {
            Regex("青チャート|チャート式|基礎からの").containsMatchIn(s) -> R.drawable.fav_chart
            s.contains("サクシード") -> R.drawable.fav_succeed
            else -> R.drawable.fav_sviewer
        }
    }

    private fun refreshChip(tab: Tab) {
        val active = tabs.indexOf(tab) == current
        tab.chip.text = tab.state.title.ifBlank { "タブ" }.take(14)
        ContextCompat.getDrawable(this, faviconFor(tab.state))?.let { d ->
            d.setBounds(0, 0, 20.dp(), 20.dp())
            tab.chip.setCompoundDrawablesRelative(d, null, null, null)
        }
        tab.chip.background = GradientDrawable().apply {
            cornerRadius = 16.dp().toFloat()
            setColor(if (active) 0x55FFFFFF else 0x00FFFFFF)
            setStroke(1.dp(), 0x88FFFFFF.toInt())
        }
    }

    /**
     * 表示の切り替えだけを行う。全タブを VISIBLE のまま重ね、選んだタブを最前面に出す。
     * 裏のタブにも「非表示」や onPause を通知しないので、ページ側の再読み込みが起きない。
     */
    private fun selectTab(index: Int) {
        if (index !in tabs.indices) return
        current = index
        tabs.forEach { refreshChip(it) }
        val t = tabs[index]
        t.web.bringToFront()
        if (!t.loaded) { t.loaded = true; t.web.loadUrl(t.state.url) }
        tabStrip.post { tabScroll.smoothScrollTo(t.chip.left - 24.dp(), 0) }
        loadInkForCurrent()
        updateNavButtons()
        persistTabs()
    }

    private fun newTab(url: String, select: Boolean, title: String = "新しいタブ") {
        addTab(TabState(title = title, url = url))
        if (select) selectTab(tabs.size - 1) else persistTabs()
    }

    private fun closeTab(tab: Tab) {
        if (tabs.size == 1) {
            tab.state.title = "本棚"; tab.state.customTitle = false
            tab.web.loadUrl(HOME_URL)
            refreshChip(tab)
            return
        }
        val idx = tabs.indexOf(tab)
        webContainer.removeView(tab.web)
        tabStrip.removeView(tab.chip)
        runCatching { tab.web.destroy() }
        tabs.removeAt(idx)
        selectTab(if (current >= tabs.size) tabs.size - 1 else if (idx < current) current - 1 else current.coerceAtMost(tabs.size - 1))
    }

    private fun tabMenu(tab: Tab, anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "タブ名を変更")
            menu.add(0, 2, 1, "タブを閉じる")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> renameTabDialog(tab)
                    2 -> closeTab(tab)
                }
                true
            }
        }.show()
    }

    private fun renameTabDialog(tab: Tab) {
        val input = materialInput(if (tab.state.customTitle) tab.state.title else "")
        AlertDialog.Builder(this)
            .setTitle("タブ名（教材名）")
            .setView(padded(input))
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                tab.state.customTitle = name.isNotEmpty()
                tab.state.title = name.ifEmpty { tab.web.title.orEmpty() }
                refreshChip(tab)
                persistTabs()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun persistTabs() {
        if (tabs.isEmpty()) return
        val states = tabs.map { it.state.copy() }
        val sig = states.joinToString("|") { "${it.id},${it.title},${it.url},${it.customTitle}" } + "#$current"
        if (sig == lastTabsSignature) return
        lastTabsSignature = sig
        store.tabs = states.toMutableList()
        store.activeTab = current
        store.sessionUpdatedAt = System.currentTimeMillis()
        store.save()
    }

    // =====================================================================
    // WebView（§4・§5.1・§8）
    // =====================================================================

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    private fun createWebView(tab: Tab): WebView {
        val w = WebView(this)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = true
            allowFileAccess = false
            allowContentAccess = false
        }
        // ソーシャルログインは cognito ドメイン経由なのでサードパーティCookieを許可（§5.1）
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)

        // 進捗ボタン: sviewer.jp の全フレーム（iframe含む）に progress.js を入れ、アプリと通信する
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(w, "cvBridge", SVIEWER_ORIGINS) { _, message, _, _, replyProxy ->
                message.data?.let { onBridgeMessage(tab, it, replyProxy) }
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(w, progressJs, SVIEWER_ORIGINS) }
        }

        w.webViewClient = Client(tab)
        w.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!tab.state.customTitle && !title.isNullOrBlank() &&
                    Domains.isSviewer(Uri.parse(view.url ?: "").host)
                ) {
                    tab.state.title = title
                    refreshChip(tab)
                }
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (tabs.getOrNull(current) !== tab) return
                loadingBar.progress = newProgress
                loadingBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }
        return w
    }

    private inner class Client(private val tab: Tab) : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return false
            return handleNavigation(request.url)
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            tab.proxies.clear()
        }

        override fun onPageFinished(view: WebView, url: String) {
            injectAll(view, url)
            CookieManager.getInstance().flush()
            if (tabs.getOrNull(current) === tab) updateNavButtons()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            onUrlChanged(tab, url)
            if (tabs.getOrNull(current) === tab) updateNavButtons()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            recreateWebView(tab)
            return true
        }
    }

    /** @return true なら WebView では開かない */
    private fun handleNavigation(uri: Uri): Boolean {
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> if (Domains.allowed(uri.host)) false else { openExternal(uri); true }
            "about", "data", "blob", "javascript" -> false
            else -> { openExternal(uri); true }
        }
    }

    private fun openExternal(uri: Uri) {
        suppressLockOnce = true
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            suppressLockOnce = false
            toast("開けるアプリがありません")
        }
    }

    private fun onUrlChanged(tab: Tab, url: String) {
        val u = Uri.parse(url)
        // 前回ページとして残すのは sviewer.jp の画面だけ（ログイン途中の一時URLは残さない）
        if (Domains.isSviewer(u.host) && u.getQueryParameter("code") == null) {
            tab.state.url = url
            refreshChip(tab)
            persistTabs()
        }
        if (tabs.getOrNull(current) === tab) loadInkForCurrent()
        injectStyle(tab.web, url)
    }

    private fun injectStyle(view: WebView, url: String) {
        if (!Domains.isSviewer(Uri.parse(url).host)) return
        view.evaluateJavascript(
            Injector.styleScript(store.getBool("darkMode"), store.getString("customCss")), null,
        )
    }

    private fun injectAll(view: WebView, url: String) {
        val host = Uri.parse(url).host
        injectStyle(view, url)
        if (Domains.isSviewer(host)) {
            // document-start 注入が使えない古い WebView 向けの予備（トップフレームのみ）
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                view.evaluateJavascript(progressJs, null)
            }
            val js = store.getString("customJs")
            if (js.isNotBlank()) view.evaluateJavascript(Injector.customScript(js), null)
            tryGoogleLogin(view)
            // sviewer.jp 側にパスワード欄が出ている場合だけ数研アカウントの入力を補助する
            view.evaluateJavascript("!!document.querySelector('input[type=password]')") { has ->
                if (has == "true") injectLogin(view)
            }
        } else if (Domains.isSukenLogin(host)) {
            tryGoogleLogin(view)
            injectLogin(view)
        }
    }

    /** ログイン画面の「Googleでログイン」を自動で押す。60秒に1回まで。描画待ちで数回試す。 */
    private fun tryGoogleLogin(view: WebView, attempt: Int = 0) {
        if (!prefs.googleAutoLogin) return
        if (System.currentTimeMillis() - prefs.lastAutoLoginAt < 60_000) return
        view.evaluateJavascript(Injector.GOOGLE_CLICK_SCRIPT) { r ->
            if (r == "\"clicked\"") {
                prefs.lastAutoLoginAt = System.currentTimeMillis()
                toast("Googleで再ログインしています…")
            } else if (attempt < 3) {
                view.postDelayed({ tryGoogleLogin(view, attempt + 1) }, 1500)
            }
        }
    }

    /** §5.2 数研アカウントの自動入力（ID/パスワード登録時のみ）。自動送信は60秒に1回まで。 */
    private fun injectLogin(view: WebView) {
        val cred = if (prefs.autoLogin) CredentialStore.load(this) else null
        val now = System.currentTimeMillis()
        val submit = cred != null && !prefs.googleAutoLogin && now - prefs.lastAutoLoginAt > 60_000
        if (submit) prefs.lastAutoLoginAt = now
        view.evaluateJavascript(Injector.loginScript(cred, submit), null)
    }

    private fun recreateWebView(tab: Tab) {
        val idx = webContainer.indexOfChild(tab.web)
        webContainer.removeView(tab.web)
        runCatching { tab.web.destroy() }
        tab.proxies.clear()
        tab.web = createWebView(tab)
        webContainer.addView(tab.web, if (idx >= 0) idx else 0, matchParent())
        if (tabs.indexOf(tab) == current) tab.web.bringToFront()
        if (tab.loaded) tab.web.loadUrl(tab.state.url)
    }

    // =====================================================================
    // 進捗ボタン（progress.js との通信）
    // =====================================================================

    private fun onBridgeMessage(tab: Tab, data: String, proxy: JavaScriptReplyProxy) {
        val m = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (tab.proxies.none { it === proxy }) tab.proxies += proxy
        when (m.optString("t")) {
            "hello" -> post(proxy, store.progressState(pinMode))
            "pinAt" -> if (tabs.getOrNull(current) === tab) pinDialog(tab, null, m)
            "mark" -> {
                store.addMark(m.optString("id"), m.optString("material"), m.optString("number"),
                    m.optString("sub"), m.optString("mark"))
                broadcastProgress()
            }
            "undo" -> { store.undoMark(m.optString("id")); broadcastProgress() }
            "pinEdit" -> store.pins[m.optString("pinId")]?.let { pinDialog(tab, it, null) }
            "dump" -> dumpResults?.put(m.optJSONObject("data") ?: JSONObject())
        }
    }

    @SuppressLint("RequiresFeature")
    private fun post(proxy: JavaScriptReplyProxy, msg: String) {
        runCatching { proxy.postMessage(msg) }
    }

    private fun broadcastProgress() {
        val s = store.progressState(pinMode)
        tabs.forEach { t -> t.proxies.toList().forEach { post(it, s) } }
    }

    private fun setPinMode(on: Boolean) {
        if (on && drawing.editing) setEditing(false)
        if (on && tabs.getOrNull(current)?.proxies.isNullOrEmpty()) {
            toast("このページでは進捗ボタンを使えません（sviewer.jp の教材ページで使ってください）")
            return
        }
        pinMode = on
        pinBar.visibility = if (on) View.VISIBLE else View.GONE
        pinButton.setBackgroundColor(if (on) 0x44FFFFFF else Color.TRANSPARENT)
        val msg = JSONObject().put("t", "mode").put("pinMode", on).toString()
        tabs.forEach { t -> t.proxies.toList().forEach { post(it, msg) } }
    }

    private fun currentMaterialGuess(tab: Tab?): String =
        tab?.state?.takeIf { it.customTitle }?.title ?: lastPinMaterial

    /** 番号の数字部分を +1 した候補（続けて置くときの手間を減らす） */
    private fun nextNumber(n: String): String {
        val m = Regex("(\\d+)(?!.*\\d)").find(n) ?: return ""
        return n.replaceRange(m.range, (m.value.toInt() + 1).toString())
    }

    private fun pinDialog(tab: Tab, existing: Pin?, req: JSONObject?) {
        val material = materialInput(existing?.material ?: currentMaterialGuess(tab))
        val number = EditText(this).apply {
            hint = "問題番号（例: 164、例題23）"
            setText(existing?.number ?: nextNumber(lastPinNumber))
            isSingleLine = true
            selectAll()
        }
        val subs = EditText(this).apply {
            hint = "小問の数（(1)(2)…で分ける場合。分けないなら空欄）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(existing?.subs?.takeIf { it.size > 1 }?.size?.toString() ?: "")
            isSingleLine = true
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(material); addView(number); addView(subs)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "進捗ボタンを置く" else "進捗ボタンを編集")
            .setView(padded(box))
            .setPositiveButton("保存") { _, _ ->
                val mat = material.text.toString().trim()
                val num = number.text.toString().trim()
                if (num.isEmpty()) { toast("問題番号を入れてください"); return@setPositiveButton }
                val n = subs.text.toString().toIntOrNull() ?: 0
                val subList = if (n >= 2) (1..minOf(n, 20)).map { "($it)" } else listOf("")
                val p = existing ?: Pin(
                    UUID.randomUUID().toString(), "", "", listOf(""),
                    req?.optString("url").orEmpty(), req?.optString("page").orEmpty(),
                    (req?.optJSONObject("anchor") ?: JSONObject()).toString(),
                    req?.optDouble("x") ?: 0.0, req?.optDouble("y") ?: 0.0, 0,
                )
                p.material = mat; p.number = num; p.subs = subList
                store.putPin(p)
                lastPinMaterial = mat; lastPinNumber = num
                broadcastProgress()
            }
            .apply {
                if (existing != null) setNeutralButton("ボタンを削除") { _, _ ->
                    store.deletePin(existing.id)
                    broadcastProgress()
                    toast("ボタンを削除しました（記録は残ります）")
                }
            }
            .setNegativeButton("キャンセル", null)
            .create()
        dialog.show()
        number.requestFocus()
    }

    private fun problemLabel(r: ProblemRecord) = "${r.number}${r.sub}"

    private fun progressListDialog() {
        val list = store.liveProblems()
        if (list.isEmpty()) {
            AlertDialog.Builder(this).setTitle("進捗")
                .setMessage("まだ記録がありません。\n◎ で紙面の問題番号の近くにボタンを置き、押して ⭕🔺❌ を付けてください。")
                .setPositiveButton("OK", null).show()
            return
        }
        val labels = list.map { r ->
            val hist = r.entries.asReversed().take(5).joinToString(" ") { it.mark + store.shortDate(it.date) }
            "${r.material}  ${problemLabel(r)}\n　$hist"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("進捗（タップでそのページへ）")
            .setItems(labels) { _, i ->
                val r = list[i]
                val pin = store.livePins().firstOrNull {
                    it.material == r.material && it.number == r.number && r.sub in it.subs
                }
                if (pin == null || pin.url.isBlank()) { toast("ボタンの場所が見つかりません"); return@setItems }
                tabs.getOrNull(current)?.let { t -> t.loaded = true; t.web.loadUrl(pin.url) }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    /** 開発用: ページの構造（画像・canvas・問題番号らしき文字の有無）を集めてコピー／共有できるようにする */
    private fun dumpPageStructure() {
        val tab = tabs.getOrNull(current) ?: return
        val results = JSONArray()
        dumpResults = results
        val req = JSONObject().put("t", "dump").toString()
        tab.proxies.toList().forEach { post(it, req) }
        toast("調べています…")
        webContainer.postDelayed({
            dumpResults = null
            val out = JSONObject()
                .put("app", BuildConfig.VERSION_NAME)
                .put("webview", WebViewCompat.getCurrentWebViewPackage(this)?.versionName ?: "?")
                .put("documentStart", WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
                .put("framesWithScript", tab.proxies.size)
                .put("frames", results)
                .toString(1)
            AlertDialog.Builder(this)
                .setTitle("ページ構造（${results.length()} フレーム）")
                .setMessage(out.take(3000) + if (out.length > 3000) "\n…" else "")
                .setPositiveButton("コピー") { _, _ ->
                    getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("page-structure", out))
                    toast("コピーしました")
                }
                .setNeutralButton("共有") { _, _ -> shareText(out) }
                .setNegativeButton("閉じる", null)
                .show()
        }, 1500)
    }

    // =====================================================================
    // 書き込みレイヤー（§7-1）
    // =====================================================================

    private fun currentPageKey(): String {
        val t = tabs.getOrNull(current) ?: return ""
        return t.web.url ?: t.state.url
    }

    private fun loadInkForCurrent() {
        inkKey = currentPageKey()
        drawing.strokes = store.ink[inkKey]?.strokes?.toMutableList() ?: mutableListOf()
        drawing.resetHistory()
    }

    private fun saveInk() {
        if (inkKey.isNotBlank()) store.putInk(inkKey, drawing.strokes)
    }

    private fun setEditing(on: Boolean) {
        if (on && pinMode) setPinMode(false)
        if (on) loadInkForCurrent()
        drawing.editing = on
        drawBarScroll.visibility = if (on) View.VISIBLE else View.GONE
        penButton.setBackgroundColor(if (on) 0x44FFFFFF else Color.TRANSPARENT)
        if (on && drawing.strokes.isEmpty()) toast("書き込みはこのページ（URL）ごとに保存されます")
    }

    // =====================================================================
    // ブックマーク（§6）
    // =====================================================================

    private fun padded(v: View): View = FrameLayout(this).apply {
        setPadding(20.dp(), 8.dp(), 20.dp(), 0)
        addView(v)
    }

    private fun materialInput(initial: String) = AutoCompleteTextView(this).apply {
        setText(initial)
        hint = "教材名（例: 青チャートIA）"
        setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, store.materials()))
        threshold = 1
        isSingleLine = true
    }

    private fun addBookmarkDialog(existing: Bookmark? = null) {
        val tab = tabs.getOrNull(current) ?: return
        val material = materialInput(existing?.material ?: if (tab.state.customTitle) tab.state.title else "")
        val number = EditText(this).apply {
            hint = "番号（例: 164、例題23）"
            setText(existing?.number ?: "")
            isSingleLine = true
        }
        val memo = EditText(this).apply {
            hint = "メモ（任意）"
            setText(existing?.memo ?: "")
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(material); addView(number); addView(memo)
        }
        if (existing == null && material.text.isBlank()) {
            tab.web.evaluateJavascript(Injector.PAGE_INFO_SCRIPT) { raw ->
                runCatching {
                    val o = JSONObject(JSONObject("{\"v\":$raw}").getString("v"))
                    if (material.text.isBlank()) material.setText(o.optString("heading").ifBlank { o.optString("title") })
                }
            }
        }
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "ブックマークに追加" else "ブックマークを編集")
            .setView(padded(box))
            .setPositiveButton("保存") { _, _ ->
                val m = material.text.toString().trim()
                val n = number.text.toString().trim()
                if (m.isEmpty() && n.isEmpty()) { toast("教材名か番号を入れてください"); return@setPositiveButton }
                val b = existing ?: Bookmark(UUID.randomUUID().toString(), "", "", "", tab.web.url ?: tab.state.url, 0)
                b.material = m; b.number = n; b.memo = memo.text.toString().trim()
                store.putBookmark(b)
                toast("保存しました")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun bookmarkLabel(b: Bookmark) =
        listOf(b.material, b.number).filter { it.isNotBlank() }.joinToString("  ") +
            if (b.memo.isNotBlank()) "\n　${b.memo}" else ""

    private fun bookmarkListDialog() {
        val list = store.liveBookmarks()
        if (list.isEmpty()) {
            AlertDialog.Builder(this).setTitle("ブックマーク")
                .setMessage("まだありません。☆ で「教材名＋番号」を保存できます。")
                .setPositiveButton("OK", null).show()
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("ブックマーク（長押しで編集）")
            .setItems(list.map { bookmarkLabel(it) }.toTypedArray()) { _, i -> openBookmark(list[i], newTab = false) }
            .setNegativeButton("閉じる", null)
            .create()
        dialog.setOnShowListener {
            dialog.listView.setOnItemLongClickListener { _, _, i, _ ->
                dialog.dismiss()
                bookmarkActions(list[i])
                true
            }
        }
        dialog.show()
    }

    private fun bookmarkActions(b: Bookmark) {
        AlertDialog.Builder(this)
            .setTitle(bookmarkLabel(b).lines().first())
            .setItems(arrayOf("新しいタブで開く", "編集", "共有", "削除")) { _, i ->
                when (i) {
                    0 -> openBookmark(b, newTab = true)
                    1 -> addBookmarkDialog(b)
                    2 -> shareText("${b.material} ${b.number}".trim() + "\n" + b.url)
                    3 -> { store.deleteBookmark(b.id); toast("削除しました") }
                }
            }.show()
    }

    /** 同じ教材名のタブがあればそこで開く（教材ごとにタブを分けて行き来できるように） */
    private fun openBookmark(b: Bookmark, newTab: Boolean) {
        if (newTab) {
            newTab(b.url, select = true, title = b.material.ifBlank { "新しいタブ" })
            tabs.last().state.customTitle = b.material.isNotBlank()
            persistTabs()
            return
        }
        val target = tabs.indexOfFirst { it.state.customTitle && it.state.title == b.material }
        if (target >= 0 && target != current) selectTab(target)
        val t = tabs[current]
        t.loaded = true
        t.web.loadUrl(b.url)
    }

    private fun shareText(text: String) {
        suppressLockOnce = true
        startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "共有",
        ))
    }

    // =====================================================================
    // メニュー・設定
    // =====================================================================

    private fun showMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val m = popup.menu
        m.add(0, 1, 0, "タブ名（教材名）を変更")
        m.add(0, 2, 1, "タブを閉じる")
        m.add(0, 3, 2, "進捗一覧")
        m.add(0, 4, 3, "このページを共有")
        m.add(0, 5, 4, "再読み込み")
        m.add(0, 6, 5, "本棚（トップ）へ")
        m.add(0, 7, 6, "スリープ防止").setCheckable(true).isChecked = store.getBool("keepScreenOn")
        m.add(0, 8, 7, "全画面表示").setCheckable(true).isChecked = store.getBool("fullscreen")
        m.add(0, 9, 8, "ダークモード").setCheckable(true).isChecked = store.getBool("darkMode")
        m.add(0, 10, 9, "画面の向き…")
        m.add(0, 11, 10, "設定…")
        m.add(0, 12, 11, "ページ構造を調べる（開発用）")
        popup.setOnMenuItemClickListener { item ->
            val tab = tabs.getOrNull(current)
            when (item.itemId) {
                1 -> tab?.let { renameTabDialog(it) }
                2 -> tab?.let { closeTab(it) }
                3 -> progressListDialog()
                4 -> tab?.let { shareText("${it.state.title}\n${it.web.url ?: it.state.url}") }
                5 -> tab?.web?.reload()
                6 -> tab?.web?.loadUrl(HOME_URL)
                7 -> { store.setSetting("keepScreenOn", !store.getBool("keepScreenOn")); applySettings() }
                8 -> { store.setSetting("fullscreen", !store.getBool("fullscreen")); applySettings() }
                9 -> { store.setSetting("darkMode", !store.getBool("darkMode")); applySettings() }
                10 -> orientationDialog()
                11 -> settingsDialog()
                12 -> dumpPageStructure()
            }
            true
        }
        popup.show()
    }

    private fun orientationDialog() {
        val keys = arrayOf("auto", "portrait", "landscape")
        val labels = arrayOf("自動回転", "縦に固定", "横に固定")
        AlertDialog.Builder(this)
            .setTitle("画面の向き")
            .setSingleChoiceItems(labels, keys.indexOf(store.getString("orientation", "auto")).coerceAtLeast(0)) { d, i ->
                store.setSetting("orientation", keys[i]); applySettings(); d.dismiss()
            }.show()
    }

    /** 同期される設定を画面に反映 */
    private fun applySettings() {
        if (store.getBool("keepScreenOn")) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        requestedOrientation = when (store.getString("orientation", "auto")) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }

        val ctl = WindowCompat.getInsetsController(window, window.decorView)
        if (store.getBool("fullscreen")) {
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctl.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            ctl.show(WindowInsetsCompat.Type.systemBars())
        }

        drawing.stylusOnly = store.getBool("stylusOnly")
        tabs.filter { it.loaded }.forEach { t -> t.web.url?.let { injectStyle(t.web, it) } }
    }

    private fun onOff(b: Boolean) = if (b) "ON" else "OFF"

    private fun settingsDialog() {
        val syncStatus = when {
            !sync.enabled -> "未設定"
            prefs.lastSyncAt == 0L -> "設定済み（未同期）"
            else -> "最終 " + SimpleDateFormat("M/d HH:mm", Locale.JAPAN).format(Date(prefs.lastSyncAt))
        }
        val items = arrayOf(
            "Googleで自動再ログイン: " + onOff(prefs.googleAutoLogin),
            "起動時の指紋ロック: " + onOff(prefs.appLock),
            "オンライン保存（同期）: $syncStatus",
            "書き込みはスタイラスのみ: " + onOff(store.getBool("stylusOnly")),
            "カスタムCSS（見た目の改変）",
            "カスタムJS（操作の改変）",
            "ログアウト（Cookie削除）",
            "数研アカウントのID・パスワード（" + (if (CredentialStore.has(this)) "登録済み" else "未登録") + "）",
            "数研アカウントで自動再ログイン: " + onOff(prefs.autoLogin),
            "このアプリについて",
        )
        AlertDialog.Builder(this)
            .setTitle("設定")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> {
                        prefs.googleAutoLogin = !prefs.googleAutoLogin
                        toast("Googleで自動再ログイン: " + onOff(prefs.googleAutoLogin))
                    }
                    1 -> toggleAppLock()
                    2 -> syncDialog()
                    3 -> { store.setSetting("stylusOnly", !store.getBool("stylusOnly")); applySettings(); settingsDialog() }
                    4 -> codeDialog("カスタムCSS", "customCss", "例: .header{display:none}")
                    5 -> codeDialog("カスタムJS", "customJs", "ページ読み込み時に1回実行されます")
                    6 -> logoutDialog()
                    7 -> credentialsDialog()
                    8 -> toggleAutoLogin()
                    9 -> AlertDialog.Builder(this).setTitle(getString(R.string.app_name))
                        .setMessage("バージョン ${BuildConfig.VERSION_NAME}\n\nエスビューア（sviewer.jp）を表示する個人用ブラウザです。教材の取得・表示は公式サイトのまま行います。")
                        .setPositiveButton("OK", null).show()
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun credentialsDialog() {
        val saved = CredentialStore.load(this)
        val id = EditText(this).apply {
            hint = "数研アカウントのID（メールアドレス）"
            setText(saved?.first ?: "")
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val pw = EditText(this).apply {
            hint = "パスワード"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val note = TextView(this).apply {
            text = "Googleログインを使う場合は不要です。\n端末内だけに暗号化して保存します（オンラインには送りません）。"
            textSize = 12f
            setPadding(0, 8.dp(), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(id); addView(pw); addView(note)
        }
        AlertDialog.Builder(this)
            .setTitle("数研アカウント")
            .setView(padded(box))
            .setPositiveButton("保存") { _, _ ->
                val i = id.text.toString().trim()
                val p = pw.text.toString().ifEmpty { saved?.second.orEmpty() }
                if (i.isEmpty() || p.isEmpty()) { toast("IDとパスワードを入れてください"); return@setPositiveButton }
                CredentialStore.save(this, i, p)
                prefs.autoLogin = true
                toast("保存しました（数研アカウントで自動再ログイン ON）")
            }
            .apply {
                if (saved != null) setNeutralButton("削除") { _, _ ->
                    CredentialStore.clear(this@MainActivity); prefs.autoLogin = false; toast("削除しました")
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun toggleAutoLogin() {
        if (!prefs.autoLogin && !CredentialStore.has(this)) {
            toast("先にID・パスワードを登録してください")
            credentialsDialog()
            return
        }
        prefs.autoLogin = !prefs.autoLogin
        toast("数研アカウントで自動再ログイン: " + onOff(prefs.autoLogin))
    }

    private fun authenticators() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        else BiometricManager.Authenticators.BIOMETRIC_WEAK

    private fun toggleAppLock() {
        if (!prefs.appLock) {
            val can = BiometricManager.from(this).canAuthenticate(authenticators())
            if (can != BiometricManager.BIOMETRIC_SUCCESS) {
                toast("この端末では指紋／画面ロックが設定されていません")
                return
            }
        }
        prefs.appLock = !prefs.appLock
        toast("起動時の指紋ロック: " + onOff(prefs.appLock))
    }

    private fun updateLockOverlay() {
        lockOverlay.visibility = if (locked) View.VISIBLE else View.GONE
    }

    private fun authenticate() {
        if (!locked) return
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.app_name))
            .setSubtitle("ロックを解除")
            .setAllowedAuthenticators(authenticators())
            .apply { if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) setNegativeButtonText("キャンセル") }
            .build()
        BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                locked = false
                updateLockOverlay()
            }
        }).authenticate(info)
    }

    private fun syncDialog() {
        val items = mutableListOf(
            "新しく同期ファイルを作る（Googleドライブ等を選択）",
            "既存の同期ファイルを選ぶ（機種変更時の復元）",
        )
        if (sync.enabled) { items += "今すぐ同期"; items += "同期を解除" }
        val msgLine = if (lastSyncMessage.isNotBlank()) "（$lastSyncMessage）" else ""
        AlertDialog.Builder(this)
            .setTitle("オンライン保存 $msgLine")
            .setItems(items.toTypedArray()) { _, i ->
                suppressLockOnce = true
                when (i) {
                    0 -> createSyncFile.launch("chart-viewer-sync.json")
                    1 -> openSyncFile.launch(arrayOf("application/json", "application/octet-stream", "text/plain"))
                    2 -> sync.syncNow { ok -> toast(if (ok) "同期しました" else "同期できませんでした: $lastSyncMessage") }
                    3 -> { prefs.syncUri = null; prefs.syncDirty = false; toast("同期を解除しました") }
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun attachSyncFile(uri: Uri, restore: Boolean) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        prefs.syncUri = uri
        prefs.syncDirty = true
        if (restore) {
            // 復元時は同期ファイル側のタブ構成を優先する
            store.sessionUpdatedAt = 0
            lastTabsSignature = ""
        }
        sync.syncNow { ok ->
            if (!ok) { toast("同期できませんでした: $lastSyncMessage"); return@syncNow }
            if (restore) {
                restoreTabs()
                applySettings()
                toast("同期ファイルから復元しました")
            } else toast("同期ファイルを作成しました")
        }
    }

    private fun codeDialog(title: String, key: String, hintText: String) {
        val input = EditText(this).apply {
            setText(store.getString(key))
            hint = hintText
            minLines = 6
            gravity = Gravity.TOP or Gravity.START
            typeface = Typeface.MONOSPACE
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(padded(input))
            .setPositiveButton("保存") { _, _ ->
                store.setSetting(key, input.text.toString())
                applySettings()
                if (key == "customJs") toast("再読み込み後に反映されます")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun logoutDialog() {
        val alsoCred = CheckBox(this).apply {
            text = "保存したID・パスワードも削除する"
            isChecked = true
            visibility = if (CredentialStore.has(this@MainActivity)) View.VISIBLE else View.GONE
        }
        AlertDialog.Builder(this)
            .setTitle("ログアウト")
            .setMessage("Cookie・サイトのデータを削除します。ブックマーク・進捗・書き込みは残ります。")
            .setView(padded(alsoCred))
            .setPositiveButton("ログアウト") { _, _ ->
                if (alsoCred.isChecked) { CredentialStore.clear(this); prefs.autoLogin = false }
                prefs.lastAutoLoginAt = System.currentTimeMillis() // 直後の自動再ログインを防ぐ
                CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
                WebStorage.getInstance().deleteAllData()
                tabs.forEachIndexed { i, t ->
                    t.web.clearCache(true)
                    t.web.clearHistory()
                    if (i == current) { t.loaded = true; t.web.loadUrl(HOME_URL) } else t.loaded = false
                }
                toast("ログアウトしました")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }
}
