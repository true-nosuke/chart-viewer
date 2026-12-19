package jp.nosuke.chartviewer

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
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
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private inner class Tab(val state: TabState, val chip: TextView) {
        lateinit var web: WebView
        var loaded = false
        /** このタブ内で progress.js（層B）が動いているフレームへの返信口 */
        val proxies = mutableListOf<JavaScriptReplyProxy>()
        /** §4.3 画面単位の履歴（#page のページ送りは積まない） */
        val screens = mutableListOf<String>()
        val forward = mutableListOf<String>()
        /** 紙面で開いた印刷ページ（新しい順） */
        val pageHistory = mutableListOf<Int>()
        var navigatingHistory = false
        /** このタブを開いた元のタブ（スライド → 紙面へ戻る用） */
        var originTabId: String? = null
        var lastUsed = 0L
        /** 層C: 公式ツールバーを一時的に表示しているか（ページを読み込み直すと隠す状態に戻る） */
        var showOfficialToolbar = false
        /** 層B: ページを最後に押した位置（直後にスライドが開いたら、その問題のボタンとして覚える） */
        var lastTap: JSONObject? = null
        var lastTapAt = 0L
        /** タップ情報より先にスライドが開いたとき用（教材ID, 問題コード, 時刻） */
        var pendingIcon: Triple<String, String, Long>? = null

        val url: String get() = (if (loaded) web.url else null)?.takeIf { !it.startsWith("about:") } ?: state.url
        val loc: Loc get() = Urls.parse(url)
    }

    private lateinit var store: Store
    private lateinit var prefs: AppPrefs
    private lateinit var sync: SyncManager

    private lateinit var root: LinearLayout
    private lateinit var tabStrip: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var addTabChip: TextView
    private lateinit var backButton: TextView
    private lateinit var forwardButton: TextView
    private lateinit var panelButton: TextView
    private lateinit var reviewButton: TextView
    private var pinButton: TextView? = null
    /** 層C「公式ツールバーを隠す」のときだけ作るボタン */
    private val officialButtons = mutableListOf<Pair<TextView, Set<Kind>>>()
    private var officialToggle: TextView? = null
    private lateinit var loginBanner: TextView
    private lateinit var pinBar: LinearLayout
    private lateinit var loadingBar: ProgressBar
    private lateinit var webContainer: FrameLayout
    private lateinit var panel: LinearLayout
    private lateinit var panelList: LinearLayout
    private lateinit var recordBar: HorizontalScrollView
    private lateinit var recordRow: LinearLayout
    private lateinit var lockOverlay: FrameLayout
    private lateinit var confetti: ConfettiView
    private val closedTabs = ArrayDeque<TabState>()
    private var lastLearnNote = "まだなし"
    private var diagResults: org.json.JSONArray? = null

    private val tabs = mutableListOf<Tab>()
    private var current = 0
    private var lastTabsSignature = ""
    private var locked = false
    private var suppressLockOnce = false
    private var lastPullAt = 0L
    private var lastSyncMessage = ""
    private var pinMode = false
    private var panelOpen = false
    private val progressJs by lazy { assets.open("progress.js").bufferedReader().use { it.readText() } }

    private val toolbarColor = 0xFF1E4FA3.toInt()
    private val marks = listOf("⭕", "🔺", "❌")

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
            broadcastProgress()
            refreshBars()
        }
        sync.register()

        CookieManager.getInstance().setAcceptCookie(true)
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

        buildUi()
        restoreTabs()
        applySettings()
        maybeAutoCheckUpdate()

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
        refreshBars()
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
        if (pinMode) { setPinMode(false); return }
        if (panelOpen) { setPanel(false); return }
        val t = currentTab ?: run { finish(); return }
        if (!screenBack(t)) finish()
    }

    private val currentTab get() = tabs.getOrNull(current)

    // =====================================================================
    // 画面の組み立て
    // =====================================================================

    private fun buildUi() {
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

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
            setOnClickListener { routeOpen(Urls.SHELF, currentTab) }
        }
        tabStrip.addView(addTabChip)
        tabScroll.addView(tabStrip)

        backButton = toolButton("←", "前の画面") { currentTab?.let { screenBack(it) } }
        backButton.setOnLongClickListener { pageHistoryDialog(); true }
        forwardButton = toolButton("→", "次の画面") { currentTab?.let { screenForward(it) } }
        panelButton = toolButton("問", "この見開きの問題") { setPanel(!panelOpen) }
        reviewButton = toolButton("復", "復習リスト") { reviewDialog() }
        val more = toolButton("⋮", "メニュー") {}
        more.setOnClickListener { showMenu(it) }
        val actions = mutableListOf(
            toolButton("🔍", "番号ジャンプ") { jumpBoard() },
            toolButton("🔖", "しおり") { shioriDialog() },
            panelButton, reviewButton,
        )
        if (prefs.layerOverlay) {
            pinButton = toolButton("◎", "進捗ボタンを置く") { setPinMode(!pinMode) }.also { actions += it }
        }
        // 層C: 公式ツールバーを隠したときの代わりのボタン（層C が OFF なら作らない）
        if (officialToolbarHidden()) {
            fun ob(label: String, desc: String, kinds: Set<Kind>, onClick: () -> Unit) =
                toolButton(label, desc, onClick).apply { textSize = 15f }.also { officialButtons += it to kinds; actions.add(0, it) }
            val both = setOf(Kind.VIEWER, Kind.SLIDE)
            // actions.add(0, …) で先頭に入れるので、並べたい順の逆に作る
            officialToggle = ob("公式", "公式ツールバーを一時表示", both) { toggleOfficialToolbar() }
            ob("›", "次へ（公式）", both) { officialPage(next = true) }
            ob("‹", "前へ（公式）", both) { officialPage(next = false) }
            ob("連携", "教材連携（公式）", both) { clickOfficial("教材連携", "教材連携") }
            ob("目次", "目次（公式）", setOf(Kind.VIEWER)) { clickOfficial("目次", "目次") }
        }
        actions += more

        val narrow = resources.configuration.screenWidthDp < 600
        fun bar() = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(toolbarColor)
        }
        if (narrow) {
            val row1 = bar()
            row1.addView(tabScroll, LinearLayout.LayoutParams(0, 44.dp(), 1f))
            val row2 = bar()
            row2.addView(backButton); row2.addView(forwardButton)
            row2.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            actions.forEach { row2.addView(it) }
            root.addView(row1); root.addView(row2)
        } else {
            val row = bar()
            row.addView(backButton); row.addView(forwardButton)
            row.addView(tabScroll, LinearLayout.LayoutParams(0, 48.dp(), 1f))
            actions.forEach { row.addView(it) }
            root.addView(row)
        }

        // ---- ログイン切れの帯（§4.1） ----
        loginBanner = TextView(this).apply {
            setBackgroundColor(0xFFFFE08A.toInt())
            setTextColor(0xFF4A3800.toInt())
            textSize = 14f
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }
        root.addView(loginBanner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---- 進捗ボタン設置バー（層B） ----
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

        // ---- 本体（WebView ＋ 問題パネル） ----
        val content = FrameLayout(this)
        webContainer = FrameLayout(this)
        content.addView(webContainer, matchParent())
        panelList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12.dp(), 8.dp(), 12.dp(), 12.dp())
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF7F9FD.toInt())
            elevation = 8.dp().toFloat()
            visibility = View.GONE
            isClickable = true
            addView(ScrollView(this@MainActivity).apply { addView(panelList) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        content.addView(panel, FrameLayout.LayoutParams(300.dp(), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- スライドの記録バー（§4.5） ----
        recordRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8.dp(), 0, 8.dp(), 0)
        }
        recordBar = HorizontalScrollView(this).apply {
            setBackgroundColor(0xFFF1F4FA.toInt())
            visibility = View.GONE
            addView(recordRow)
        }
        root.addView(recordBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 52.dp()))

        // ---- ロック画面 ----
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

        confetti = ConfettiView(this)
        val outer = FrameLayout(this)
        outer.addView(root, matchParent())
        outer.addView(confetti, matchParent())
        outer.addView(lockOverlay, matchParent())
        setContentView(outer)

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
            textSize = 19f
            gravity = Gravity.CENTER
            minWidth = 40.dp()
            setPadding(7.dp(), 0, 7.dp(), 0)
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
            setPadding(12.dp(), 0, 12.dp(), 0)
            setBackgroundResource(selectableBg())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 44.dp())
            setOnClickListener { onClick() }
        }

    /** 角丸の選択チップ */
    private fun chip(label: String, selected: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(14.dp(), 8.dp(), 14.dp(), 8.dp())
        setTextColor(if (selected) Color.WHITE else 0xFF1E3050.toInt())
        background = GradientDrawable().apply {
            cornerRadius = 18.dp().toFloat()
            setColor(if (selected) toolbarColor else 0xFFFFFFFF.toInt())
            setStroke(1.dp(), if (selected) toolbarColor else 0xFFB8C4DA.toInt())
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, 4.dp(), 6.dp(), 4.dp()) }
        setOnClickListener { onClick() }
    }

    private fun hScroll(child: View) = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        addView(child)
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun padded(v: View): View = FrameLayout(this).apply {
        setPadding(20.dp(), 8.dp(), 20.dp(), 0)
        addView(v)
    }

    private fun updateNavButtons() {
        val t = currentTab
        backButton.alpha = if ((t?.screens?.size ?: 0) > 1) 1f else 0.35f
        forwardButton.alpha = if (t?.forward?.isNotEmpty() == true) 1f else 0.35f
    }

    /** タブ・URL が変わったときに、記録バー・問題パネル・復習の件数を作り直す */
    private fun refreshBars() {
        if (!::recordBar.isInitialized) return
        refreshRecordBar()
        refreshPanel()
        val today = LocalDate.now()
        val due = store.reviewItems().count { !it.due.isAfter(today) }
        reviewButton.text = if (due > 0) "復$due" else "復"
        panelButton.alpha = if (currentTab?.loc?.kind == Kind.VIEWER) 1f else 0.35f
        val kind = currentTab?.loc?.kind
        officialButtons.forEach { (b, kinds) -> b.alpha = if (kind in kinds) 1f else 0.35f }
        officialToggle?.setBackgroundColor(if (currentTab?.showOfficialToolbar == true) 0x44FFFFFF else Color.TRANSPARENT)
    }

    // =====================================================================
    // タブ（§4.2）
    // =====================================================================

    private fun restoreTabs() {
        tabs.forEach { runCatching { it.web.destroy() }; tabStrip.removeView(it.chip) }
        tabs.clear()
        webContainer.removeAllViews()

        val states = store.tabs.filter { it.url.isNotBlank() }
            .ifEmpty { listOf(TabState(title = "本棚", url = Urls.SHELF)) }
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
        webContainer.addView(tab.web, 0, matchParent())
        // 1回目のタップで選択、ダブルタップで閉じる、長押しでメニュー（タッチの時刻で判定するので処理の重さに左右されない）
        val gestures = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent) = true
            override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
                if (tabs.indexOf(tab) != current) selectTab(tabs.indexOf(tab)); return true
            }
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                if (tabs.contains(tab)) closeTabWithUndo(tab); return true
            }
            override fun onLongPress(e: android.view.MotionEvent) { if (tabs.contains(tab)) tabMenu(tab, chip) }
        })
        chip.setOnTouchListener { _, ev -> gestures.onTouchEvent(ev) }
        tabStrip.addView(chip, tabStrip.indexOfChild(addTabChip), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = 4.dp() })
        tabs += tab
        refreshChip(tab)
        return tab
    }

    /** タブ名を URL から自動で付ける（手動で付けた名前は優先） */
    private fun autoTitle(tab: Tab): String {
        val loc = tab.loc
        return when (loc.kind) {
            Kind.SHELF -> "本棚"
            Kind.LOGIN -> "ログイン"
            Kind.VIEWER -> Books.short(loc.bookId) + (loc.printPage?.let { " p.$it" } ?: "")
            Kind.SLIDE -> if (loc.code != null) Codes.label(loc.bookId, loc.code) else Books.short(loc.bookId) + " 問題"
            else -> tab.state.title.ifBlank { "タブ" }
        }
    }

    private fun refreshChip(tab: Tab) {
        val active = tabs.indexOf(tab) == current
        if (!tab.state.customTitle) tab.state.title = autoTitle(tab)
        tab.chip.text = tab.state.title.take(14)
        val loc = tab.loc
        val icon = if (loc.kind == Kind.VIEWER || loc.kind == Kind.SLIDE) Books.icon(loc.bookId) else R.drawable.fav_sviewer
        ContextCompat.getDrawable(this, icon)?.let { d ->
            d.setBounds(0, 0, 20.dp(), 20.dp())
            tab.chip.setCompoundDrawablesRelative(d, null, null, null)
        }
        tab.chip.background = GradientDrawable().apply {
            cornerRadius = 16.dp().toFloat()
            setColor(if (active) 0x55FFFFFF else 0x00FFFFFF)
            // スライドのタブは黄色の枠で区別する
            setStroke(1.dp(), if (loc.kind == Kind.SLIDE) 0xFFFFD54F.toInt() else 0x88FFFFFF.toInt())
        }
    }

    /** 全タブを VISIBLE のまま重ね、選んだタブを最前面に出す（切り替えで再読み込みしない） */
    private fun selectTab(index: Int) {
        if (index !in tabs.indices) return
        current = index
        tabs.forEach { refreshChip(it) }
        val t = tabs[index]
        t.lastUsed = System.currentTimeMillis()
        t.web.bringToFront()
        if (!t.loaded) { t.loaded = true; t.web.loadUrl(t.state.url) }
        tabStrip.post { tabScroll.smoothScrollTo(t.chip.left - 24.dp(), 0) }
        updateNavButtons()
        refreshBars()
        persistTabs()
        suspendOldTabs()
    }

    /** 読み込み済みのタブが8つを超えたら、一番長く使っていないタブを休止させる */
    private fun suspendOldTabs() {
        val loaded = tabs.filter { it.loaded }
        if (loaded.size <= 8) return
        val victim = loaded.filter { it !== currentTab }.minByOrNull { it.lastUsed } ?: return
        victim.loaded = false
        victim.proxies.clear()
        victim.web.loadUrl("about:blank")
    }

    private fun newTab(url: String, origin: Tab?): Tab {
        val t = addTab(TabState(title = "", url = url))
        t.originTabId = origin?.state?.id
        t.loaded = true
        t.web.loadUrl(url)
        selectTab(tabs.size - 1)
        return t
    }

    private fun loadInTab(t: Tab, url: String) {
        t.loaded = true
        t.web.loadUrl(url)
        selectTab(tabs.indexOf(t))
    }

    /**
     * 公式が「新しいタブ」で開こうとした URL や、アプリが開く URL の行き先を決める（§4.2）。
     * 本棚は1つ、紙面は教材ごとに1つ、スライドは教材ごとに1つのタブを使い回す。
     */
    /**
     * @param fromPage 公式ページ自身が開いた（赤い本アイコン・教材連携など）なら true。
     *   このときだけ「問題コード → 紙面ページ」を覚える。番号ジャンプ・復習リスト等アプリから開いたときは、
     *   たまたま開いていた別の紙面ページを覚えてしまうので覚えない。
     */
    private fun routeOpen(url: String, source: Tab?, fromPage: Boolean = false) {
        val uri = Uri.parse(url)
        if (uri.scheme != "http" && uri.scheme != "https") { if (handleNavigation(uri)) return }
        val loc = Urls.parse(url)
        when (loc.kind) {
            Kind.EXTERNAL -> if (Domains.allowed(uri.host)) newTab(url, source) else openExternal(uri)
            Kind.SHELF -> tabs.firstOrNull { it.loc.kind == Kind.SHELF }?.let { selectTab(tabs.indexOf(it)) }
                ?: newTab(url, source)
            Kind.VIEWER -> tabs.firstOrNull { it.loc.kind == Kind.VIEWER && it.loc.bookId == loc.bookId }
                ?.let { loadInTab(it, url) } ?: newTab(url, source)
            Kind.SLIDE -> {
                val src = source?.loc
                val code = loc.code
                val book = loc.bookId
                val page = src?.printPage
                // 紙面のアイコンから開いたスライドなら「問題コード → 見開き」を覚える（§5.2）
                if (fromPage && src?.kind == Kind.VIEWER && src.bookId == book && book != null &&
                    code != null && page != null && Codes.split(code) != null
                ) store.putCodePage(code, book, page)
                if (fromPage && source != null && src?.kind == Kind.VIEWER && src.bookId == book && book != null && code != null) {
                    learnIconPin(source, book, code)
                }
                val t = tabs.firstOrNull { it.loc.kind == Kind.SLIDE && it.loc.bookId == book }
                if (t != null) {
                    if (source != null && source !== t) t.originTabId = source.state.id
                    loadInTab(t, url)
                } else newTab(url, source)
            }
            else -> newTab(url, source)
        }
    }

    /**
     * 公式が新しいウィンドウで開こうとした URL。
     * 本棚・紙面・スライドはアプリのタブで開く（§4.2）。それ以外（ログインの途中など）は v0.4 と同じく今のタブで開く。
     */
    private fun openFromPopup(url: String, source: Tab) {
        when (Urls.parse(url).kind) {
            Kind.SHELF, Kind.VIEWER, Kind.SLIDE -> routeOpen(url, source, fromPage = true)
            else -> {
                val uri = Uri.parse(url)
                if (uri.scheme == "http" || uri.scheme == "https") {
                    if (Domains.allowed(uri.host)) loadInTab(source, url) else openExternal(uri)
                } else handleNavigation(uri)
            }
        }
    }

    /** ダブルタップで閉じる。誤操作に備えて「元に戻す」を出す */
    private fun closeTabWithUndo(tab: Tab) {
        val saved = tab.state.copy(url = tab.url)
        val wasOnly = tabs.size == 1
        closeTab(tab)
        if (wasOnly) { toast("最後のタブなので本棚に戻しました"); return }
        closedTabs.addLast(saved)
        while (closedTabs.size > 10) closedTabs.removeFirst()
        com.google.android.material.snackbar.Snackbar.make(root, "「${saved.title.take(12)}」を閉じました", 4000)
            .setAction("元に戻す") {
                closedTabs.remove(saved)
                val t = newTab(saved.url, null)
                t.state.title = saved.title
                t.state.customTitle = saved.customTitle
                refreshChip(t)
                persistTabs()
            }.show()
    }

    /**
     * 層B: 紙面の問題アイコンを押した直後にその問題のスライドが開いたら、アイコンの左に記録ボタンを置く。
     * 同じ問題のボタンが既にあれば何もしない。
     */
    private fun learnIconPin(source: Tab, book: String, code: String) {
        if (!prefs.layerOverlay || Codes.split(code) == null) return
        val tap = source.lastTap
        val age = System.currentTimeMillis() - source.lastTapAt
        if (tap == null || age > 4000) {
            // 公式が指を離す前にスライドを開いた場合、タップ情報はこの後に届く。届いたら覚える
            source.pendingIcon = Triple(book, code, System.currentTimeMillis())
            lastLearnNote = "${Codes.label(book, code)}: タップ情報を待っています"
            return
        }
        source.pendingIcon = null
        source.lastTap = null
        if (store.livePins().any { it.number == code }) { lastLearnNote = "${Codes.label(book, code)}: 既にボタンあり"; return }
        lastLearnNote = "${Codes.label(book, code)}: ボタンを作成"
        store.putPin(Pin(
            UUID.randomUUID().toString(), book, code, listOf(""),
            tap.optString("url"), tap.optString("page"),
            (tap.optJSONObject("anchor") ?: JSONObject()).toString(),
            tap.optDouble("x"), tap.optDouble("y"), 0,
        ))
        broadcastProgress()
    }

    private fun closeTab(tab: Tab) {
        if (tabs.size == 1) {
            tab.state.customTitle = false
            tab.web.loadUrl(Urls.SHELF)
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
        val input = EditText(this).apply {
            setText(if (tab.state.customTitle) tab.state.title else "")
            hint = "空欄なら自動（例: 青IA p.26）"
            isSingleLine = true
        }
        AlertDialog.Builder(this)
            .setTitle("タブ名")
            .setView(padded(input))
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                tab.state.customTitle = name.isNotEmpty()
                if (name.isNotEmpty()) tab.state.title = name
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
    // 画面単位の戻る・進む（§4.3）
    // =====================================================================

    private fun screenBack(t: Tab): Boolean {
        if (t.screens.size <= 1) return false
        t.forward.add(t.screens.removeAt(t.screens.size - 1))
        t.navigatingHistory = true
        t.loaded = true
        t.web.loadUrl(t.screens.last())
        updateNavButtons()
        return true
    }

    private fun screenForward(t: Tab) {
        if (t.forward.isEmpty()) return
        val u = t.forward.removeAt(t.forward.size - 1)
        t.screens.add(u)
        t.navigatingHistory = true
        t.loaded = true
        t.web.loadUrl(u)
        updateNavButtons()
    }

    /** ← の長押し: このタブで開いた紙面ページの履歴 */
    private fun pageHistoryDialog() {
        val t = currentTab ?: return
        val book = t.loc.bookId
        if (t.loc.kind != Kind.VIEWER || book == null || t.pageHistory.isEmpty()) {
            toast("紙面のタブで開いたページの履歴が出ます"); return
        }
        val pages = t.pageHistory.toList()
        AlertDialog.Builder(this)
            .setTitle(Books.short(book) + " 開いたページ")
            .setItems(pages.map { "p.$it–${it + 1}" }.toTypedArray()) { _, i ->
                t.web.loadUrl(Urls.viewer(book, pages[i]))
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    // =====================================================================
    // WebView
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
            // 公式の「新しいタブで開く」を受け取ってアプリのタブで開くため
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mediaPlaybackRequiresUserGesture = true
            allowFileAccess = false
            allowContentAccess = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)

        // 層B: 紙面上の進捗ボタン。ON のときだけページにスクリプトを入れる
        if (prefs.layerOverlay) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(w, "cvBridge", SVIEWER_ORIGINS) { _, message, _, _, replyProxy ->
                    message.data?.let { onBridgeMessage(tab, it, replyProxy) }
                }
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching { WebViewCompat.addDocumentStartJavaScript(w, progressJs, SVIEWER_ORIGINS) }
            }
        }

        w.webViewClient = Client(tab)
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (currentTab !== tab) return
                loadingBar.progress = newProgress
                loadingBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // 行き先の URL だけを受け取る使い捨ての WebView を渡し、URL が分かったら routeOpen する
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val temp = WebView(this@MainActivity)
                var done = false
                fun take(url: String?) {
                    if (done || url.isNullOrBlank() || url.startsWith("about:")) return
                    done = true
                    temp.stopLoading()
                    temp.post { runCatching { temp.destroy() } }
                    openFromPopup(url, tab)
                }
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        take(r.url.toString()); return true
                    }
                    override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) = take(url)
                }
                transport.webView = temp
                resultMsg.sendToTarget()
                return true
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
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            onUrlChanged(tab, url)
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
        if (url.startsWith("about:")) return
        val loc = Urls.parse(url)

        if (loc.kind == Kind.LOGIN) {
            onLoginPage(tab)
            refreshChip(tab)
            return
        }
        // ログイン完了とみなすのは本棚・紙面・スライドが表示されたときだけ。
        // Google → Cognito → sviewer.jp の戻り（?code= 付き）の途中では何もしない（ここで割り込むとログインが壊れる）
        val isCallback = Uri.parse(url).getQueryParameter("code") != null
        if (!isCallback && loc.kind in setOf(Kind.SHELF, Kind.VIEWER, Kind.SLIDE)) onLoggedInPage(tab, loc)

        val book = loc.bookId
        val code = loc.code
        when (loc.kind) {
            Kind.SLIDE -> if (book != null && code != null && Codes.split(code) != null) {
                store.learn(book, code)
                prefs.touchCode(book, code)
                // 同じタブの中で紙面 → スライドに移った場合も、押したアイコンを覚える
                val prev = tab.screens.lastOrNull()?.let { Urls.parse(it) }
                val tappedJustNow = System.currentTimeMillis() - tab.lastTapAt < 4000
                if (prev?.kind == Kind.VIEWER && prev.bookId == book && tappedJustNow && !tab.navigatingHistory) {
                    prev.printPage?.let { store.putCodePage(code, book, it) }
                    learnIconPin(tab, book, code)
                }
            }
            Kind.VIEWER -> {
                book?.let { prefs.touchBook(it) }
                loc.printPage?.let { p ->
                    tab.pageHistory.remove(p); tab.pageHistory.add(0, p)
                    while (tab.pageHistory.size > 30) tab.pageHistory.removeAt(tab.pageHistory.size - 1)
                }
            }
            else -> {}
        }

        val key = Urls.screenKey(url)
        if (tab.screens.isNotEmpty() && Urls.screenKey(tab.screens.last()) == key) {
            tab.screens[tab.screens.size - 1] = url
        } else {
            tab.screens.add(url)
            if (!tab.navigatingHistory) tab.forward.clear()
            while (tab.screens.size > 50) tab.screens.removeAt(0)
        }
        tab.navigatingHistory = false

        if (loc.kind != Kind.EXTERNAL && Uri.parse(url).getQueryParameter("code") == null) {
            tab.state.url = url
            persistTabs()
        }
        refreshChip(tab)
        if (currentTab === tab) { updateNavButtons(); refreshBars() }
    }

    /** §4.1 ログイン画面に戻された = セッション切れ。記録し、帯を出し、元の URL を覚える */
    private fun onLoginPage(tab: Tab) {
        val now = System.currentTimeMillis()
        if (prefs.loggedInSince > 0) {
            prefs.loginLog = listOf("${prefs.loggedInSince},$now") + prefs.loginLog
            prefs.loggedInSince = 0
        }
        val last = tab.state.url
        if (Urls.parse(last).kind != Kind.LOGIN && (currentTab === tab || prefs.resumeUrl == null)) prefs.resumeUrl = last
        loginBanner.text = "ログインが切れました。公式の画面からログインしてください（ログイン後、元のページに戻ります）"
        loginBanner.visibility = View.VISIBLE
        if (prefs.layerModify && prefs.googleAutoLogin) tryGoogleLogin(tab.web)
    }

    private fun onLoggedInPage(tab: Tab, loc: Loc) {
        if (prefs.loggedInSince == 0L) prefs.loggedInSince = System.currentTimeMillis()
        loginBanner.visibility = View.GONE
        val resume = prefs.resumeUrl ?: return
        prefs.resumeUrl = null
        // ログイン後に公式が本棚を出したときだけ、切れる前のページへ戻す（少し待って公式の処理を終わらせる）
        if (loc.kind == Kind.SHELF && Urls.parse(resume).kind != Kind.SHELF) {
            tab.web.postDelayed({ tab.web.loadUrl(resume) }, 1500)
        }
        // ほかにログイン画面のまま止まっているタブも読み込み直す
        tabs.filter { it !== tab && it.loaded && it.loc.kind == Kind.LOGIN }.forEach { it.web.loadUrl(it.state.url) }
    }

    private fun injectAll(view: WebView, url: String) {
        val host = Uri.parse(url).host
        if (Domains.isSviewer(host) && prefs.layerOverlay &&
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) view.evaluateJavascript(progressJs, null)

        if (!prefs.layerModify) return // 層C が OFF なら公式ページには何もしない
        if (Domains.isSviewer(host) && officialToolbarHidden()) {
            val tab = tabs.firstOrNull { it.web === view }
            val kind = Urls.parse(url).kind
            if (tab != null && (kind == Kind.VIEWER || kind == Kind.SLIDE)) {
                tab.showOfficialToolbar = false // 読み込み直したら隠す状態に戻す
                view.evaluateJavascript(Injector.toolbarScript(hide = true), null)
                if (currentTab === tab) refreshBars()
            }
        }
        if (Domains.isSviewer(host)) {
            val css = store.getString("customCss")
            if (css.isNotBlank()) view.evaluateJavascript(Injector.styleScript(false, css), null)
            val js = store.getString("customJs")
            if (js.isNotBlank()) view.evaluateJavascript(Injector.customScript(js), null)
            view.evaluateJavascript("!!document.querySelector('input[type=password]')") { has ->
                if (has == "true") injectLogin(view)
            }
        } else if (Domains.isSukenLogin(host)) {
            if (prefs.googleAutoLogin) tryGoogleLogin(view)
            injectLogin(view)
        }
    }

    // ---------------- 層C: 公式ツールバーを隠す ----------------

    private fun officialToolbarHidden() = prefs.layerModify && prefs.hideOfficialToolbar

    /**
     * 隠れた公式ボタン（img[alt=...]）を click() で押す。描画が遅れている場合に備えて 0.3 秒おきに最大 10 回試し、
     * それでも無ければ黙って失敗せず、公式ツールバーの一時表示へ誘導する。
     */
    private fun clickOfficial(alt: String, label: String, attempt: Int = 0, onMissing: (() -> Unit)? = null) {
        val t = currentTab ?: return
        val kind = t.loc.kind
        if (kind != Kind.VIEWER && kind != Kind.SLIDE) { toast("紙面かスライドのタブで使えます"); return }
        t.web.evaluateJavascript(Injector.clickOfficialScript(alt)) { r ->
            when {
                r == "\"ok\"" -> {}
                attempt < 10 -> t.web.postDelayed({ clickOfficial(alt, label, attempt + 1, onMissing) }, 300)
                onMissing != null -> onMissing()
                else -> officialMissingDialog(label)
            }
        }
    }

    private fun officialMissingDialog(label: String) {
        AlertDialog.Builder(this)
            .setTitle("「$label」を使えません")
            .setMessage("公式の表示が変わったため、アプリから「$label」を押せませんでした。公式ツールバーを一時的に表示して、そこから操作してください。")
            .setPositiveButton("公式ツールバーを表示") { _, _ -> setOfficialToolbarShown(true) }
            .setNegativeButton("閉じる", null)
            .show()
    }

    /**
     * 前へ・次へ。隠れた公式ボタンへの click 委譲を優先する（公式と同じ見開き単位で進む）。
     * 紙面でボタンが見つからないときだけ、URL の #page（内部ページ番号 ±1）で送る。
     */
    private fun officialPage(next: Boolean) {
        val label = if (next) "次へ" else "前へ"
        clickOfficial(label, label) {
            val t = currentTab ?: return@clickOfficial
            val loc = t.loc
            val n = loc.internalPage
            if (loc.kind == Kind.VIEWER && n != null) {
                val to = if (next) n + 1 else maxOf(1, n - 1)
                t.web.evaluateJavascript("location.hash='page=$to'", null)
            } else officialMissingDialog(label)
        }
    }

    private fun toggleOfficialToolbar() {
        val t = currentTab ?: return
        setOfficialToolbarShown(!t.showOfficialToolbar)
    }

    private fun setOfficialToolbarShown(show: Boolean) {
        val t = currentTab ?: return
        t.showOfficialToolbar = show
        t.web.evaluateJavascript(Injector.toolbarScript(hide = !show)) { status ->
            if (!show && status.contains("hidden").not() && status.length > 2) {
                toast("公式ツールバーを隠せませんでした: " + status.trim('"'))
            }
        }
        if (show) toast("公式ツールバーを表示しました（もう一度「公式」で隠す）")
        refreshBars()
    }

    /** 層C: ログイン画面の「Googleでログイン」を自動で押す。60秒に1回まで */
    private fun tryGoogleLogin(view: WebView, attempt: Int = 0) {
        if (!prefs.layerModify || !prefs.googleAutoLogin) return
        if (System.currentTimeMillis() - prefs.lastAutoLoginAt < 60_000) return
        view.evaluateJavascript(Injector.GOOGLE_CLICK_SCRIPT) { r ->
            if (r == "\"clicked\"") {
                prefs.lastAutoLoginAt = System.currentTimeMillis()
            } else if (attempt < 3) {
                view.postDelayed({ tryGoogleLogin(view, attempt + 1) }, 1500)
            }
        }
    }

    /** 層C: 数研アカウントの自動入力（ID/パスワード登録時のみ） */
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
        if (currentTab === tab) tab.web.bringToFront()
        if (tab.loaded) tab.web.loadUrl(tab.state.url)
    }

    // =====================================================================
    // 番号ジャンプ（§5.1）とジャンプ盤
    // =====================================================================

    private fun currentBookId(): String? = currentTab?.loc?.bookId

    /**
     * タップだけで「教材・種別・番号」を選ぶ盤。
     * pick=false: 番号ジャンプ（開く）。pick=true: 問題の追加・ボタン設置（小問数も選ぶ）。
     */
    private fun jumpBoard(
        pick: Boolean = false,
        initBook: String? = null,
        initCode: String? = null,
        title: String = "番号ジャンプ",
        onDone: ((String, String, Int) -> Unit)? = null,
    ) {
        var book = initBook ?: currentBookId() ?: prefs.recentBooks.firstOrNull() ?: Books.list.first().id
        val initParts = Codes.split(initCode)
        var letter = initParts?.letter ?: prefs.lastLetter(book) ?: store.typesFor(book).firstOrNull()?.letter ?: "R"
        val digits = StringBuilder(initParts?.number?.toString() ?: "")
        var subs = if (pick) (initCode?.let { c -> store.subCounts[c]?.first } ?: prefs.lastSubCount) else 0

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(), 4.dp(), 16.dp(), 8.dp())
        }
        val bookRow = row()
        val typeRow = row()
        val display = TextView(this).apply {
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(themeTextColor())
            setPadding(4.dp(), 10.dp(), 4.dp(), 6.dp())
        }
        val subLabel = TextView(this).apply { textSize = 15f; setPadding(8.dp(), 0, 8.dp(), 0) }
        val shioriRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var dialog: AlertDialog

        // 番号を入れるとテンキーの下に公式のスライド（問題）を小さく表示する
        val previewHint = TextView(this).apply {
            text = "番号を入れると、ここに問題が出ます"
            textSize = 13f
            setPadding(2.dp(), 8.dp(), 0, 4.dp())
        }
        var preview: WebView? = null
        var previewCode = ""
        val previewTask = Runnable {
            val n = digits.toString().toIntOrNull()
            val prefix = store.prefixFor(book)
            val w = preview
            if (n == null || prefix == null || w == null) return@Runnable
            val code = Codes.build(prefix, letter, n)
            if (code == previewCode) return@Runnable
            previewCode = code
            previewHint.text = "プレビュー: " + Codes.label(book, code)
            w.visibility = View.VISIBLE
            w.loadUrl(Urls.slide(book, code))
        }

        fun refresh() {
            bookRow.removeAllViews()
            val order = (prefs.recentBooks + Books.list.map { it.id }).distinct()
                .filter { id -> Books.find(id) != null || id == book }
            order.forEach { id ->
                bookRow.addView(chip(Books.short(id), id == book) {
                    book = id
                    letter = prefs.lastLetter(id) ?: store.typesFor(id).firstOrNull()?.letter ?: letter
                    refresh()
                })
            }
            typeRow.removeAllViews()
            store.typesFor(book).forEach { ty ->
                typeRow.addView(chip(ty.name, ty.letter == letter) { letter = ty.letter; refresh() })
            }
            val tyName = Books.type(book, letter).name
            display.text = "${Books.short(book)}  $tyName  ${digits.ifEmpty { "—" }}" +
                if (pick && subs >= 2) "  (1)〜($subs)" else ""
            subLabel.text = if (subs >= 2) "小問 $subs" else "小問なし"

            // 選んだ教材のしおり（あるものだけ）
            shioriRow.removeAllViews()
            if (!pick) {
                val hs = store.shioriOf(book)
                if (hs.any { it != null }) {
                    shioriRow.addView(TextView(this).apply { text = "しおり"; textSize = 13f; setPadding(2.dp(), 8.dp(), 0, 0) })
                    val sr = row()
                    hs.forEachIndexed { i, h ->
                        if (h != null) sr.addView(colorChip("p.${h.page}", shioriColors[i]) {
                            dialog.dismiss(); routeOpen(Urls.viewer(book, h.page), currentTab)
                        })
                    }
                    shioriRow.addView(hScroll(sr))
                }
            }

            display.removeCallbacks(previewTask)
            if (digits.isEmpty()) { preview?.visibility = View.GONE; previewCode = ""; previewHint.text = "番号を入れると、ここに問題が出ます" }
            else display.postDelayed(previewTask, 700)
        }

        fun submit() {
            val n = digits.toString().toIntOrNull()
            if (n == null) { toast("番号を押してください"); return }
            val prefix = store.prefixFor(book)
            if (prefix == null) { toast("この教材の問題コードが分かりません。問題を一度スライドで開いてください"); return }
            prefs.setLastLetter(book, letter)
            if (pick) prefs.lastSubCount = subs
            val code = Codes.build(prefix, letter, n)
            dialog.dismiss()
            if (onDone != null) onDone(book, code, subs) else openProblem(book, code)
        }

        box.addView(hScroll(bookRow))
        box.addView(hScroll(typeRow))
        box.addView(display)

        val pad = GridLayout(this).apply { columnCount = 3 }
        val okLabel = if (pick) "OK" else "開く"
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "⌫", "0", okLabel).forEach { k ->
            pad.addView(TextView(this).apply {
                text = k
                textSize = if (k.length > 1) 18f else 24f
                gravity = Gravity.CENTER
                setTextColor(if (k == okLabel) Color.WHITE else 0xFF1E3050.toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 12.dp().toFloat()
                    setColor(if (k == okLabel) toolbarColor else 0xFFEEF2F9.toInt())
                }
                setOnClickListener {
                    when (k) {
                        "⌫" -> { if (digits.isNotEmpty()) digits.deleteCharAt(digits.length - 1); refresh() }
                        okLabel -> submit()
                        else -> { if (digits.length < 3) digits.append(k); refresh() }
                    }
                }
            }, GridLayout.LayoutParams().apply {
                width = 0
                height = 56.dp()
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(4.dp(), 4.dp(), 4.dp(), 4.dp())
            })
        }
        box.addView(pad)
        box.addView(previewHint)
        val pv = previewWebView()
        preview = pv
        box.addView(pv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300.dp()))

        if (pick) {
            val sr = row().apply { setPadding(0, 8.dp(), 0, 0) }
            sr.addView(chip("−") { subs = if (subs <= 2) 0 else subs - 1; refresh() })
            sr.addView(subLabel)
            sr.addView(chip("＋") { subs = if (subs < 2) 2 else minOf(subs + 1, 20); refresh() })
            box.addView(sr)
        } else {
            store.lastRecorded()?.let { r ->
                val p = Codes.split(r.number)
                if (p != null) {
                    val next = Codes.build(p.prefix, p.letter, p.number + 1)
                    box.addView(chip("続きから: " + Codes.label(r.material, next)) {
                        dialog.dismiss(); openProblem(r.material, next)
                    })
                }
            }
            box.addView(shioriRow)
            val recent = prefs.recentCodes.mapNotNull { s -> s.split("|").takeIf { it.size == 2 } }
            if (recent.isNotEmpty()) {
                box.addView(TextView(this).apply { text = "最近開いた問題"; textSize = 13f; setPadding(2.dp(), 8.dp(), 0, 0) })
                val rr = row()
                recent.forEach { (b, c) -> rr.addView(chip(Codes.label(b, c)) { dialog.dismiss(); openProblem(b, c) }) }
                box.addView(hScroll(rr))
            }
        }
        refresh()
        dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("閉じる", null)
            .create()
        dialog.setOnDismissListener {
            display.removeCallbacks(previewTask)
            preview?.let { w -> (w.parent as? ViewGroup)?.removeView(w); w.destroy() }
            preview = null
        }
        dialog.show()
    }

    /** 番号ジャンプのプレビュー用。公式のスライドをそのまま表示するだけ（新しいウィンドウ・外部遷移はしない） */
    @SuppressLint("SetJavaScriptEnabled")
    private fun previewWebView() = WebView(this).apply {
        visibility = View.GONE
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportMultipleWindows(false)
        settings.javaScriptCanOpenWindowsAutomatically = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                !Domains.isSviewer(request.url.host)
        }
    }

    private fun themeTextColor(): Int {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.textColorPrimary, tv, true)
        return if (tv.resourceId != 0) ContextCompat.getColor(this, tv.resourceId) else tv.data
    }

    private fun openProblem(bookId: String, code: String) {
        if (!store.isPrefixLearned(bookId)) {
            toast("この教材の問題コードは推定です。開けない場合は、この教材の問題を一度スライドで開いてください")
        }
        prefs.touchCode(bookId, code)
        routeOpen(Urls.slide(bookId, code), currentTab)
    }

    // =====================================================================
    // 記録（⭕🔺❌）: 共通のチップ
    // =====================================================================

    private fun markChip(bookId: String, code: String, sub: String): TextView {
        val e = store.latestEntry(store.recordId(code, sub))
        val label = sub.ifEmpty { "記録" } + " " + (e?.mark ?: "＋") + (e?.let { " " + store.shortDate(it.date) } ?: "")
        val v = chip(label) {}
        v.setOnClickListener { markMenu(v, bookId, code, sub) }
        return v
    }

    private fun markMenu(anchor: View, bookId: String, code: String, sub: String) {
        val id = store.recordId(code, sub)
        val hist = store.problems[id]?.takeIf { !it.deleted }?.entries?.asReversed()?.take(5)
            ?.joinToString(" ") { it.mark + store.shortDate(it.date) }
        PopupMenu(this, anchor).apply {
            if (!hist.isNullOrBlank()) menu.add(0, 0, 0, hist).isEnabled = false
            marks.forEachIndexed { i, m -> menu.add(0, i + 1, i + 1, m) }
            menu.add(0, 9, 9, "↩ 取り消し")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    in 1..3 -> store.markCode(bookId, code, sub, marks[item.itemId - 1])
                    9 -> store.undoMark(id)
                }
                broadcastProgress()
                refreshBars()
                if (item.itemId in 1..3) celebrate(marks[item.itemId - 1], anchor)
                true
            }
        }.show()
    }

    /** 記録したときの演出。音は出さない（軽い振動のみ）。設定でオフにできる */
    private fun celebrate(mark: String, from: View?) {
        if (!store.getBool("celebrate", true) || mark !in marks) return
        var x = -1f
        var y = -1f
        if (from != null && from.isAttachedToWindow) {
            val a = IntArray(2); val b = IntArray(2)
            from.getLocationInWindow(a); confetti.getLocationInWindow(b)
            x = (a[0] - b[0] + from.width / 2).toFloat()
            y = (a[1] - b[1] + from.height / 2).toFloat()
        }
        confetti.play(mark, x, y, store.todayOkCount())
        confetti.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mark == "⭕") android.view.HapticFeedbackConstants.CONFIRM
            else android.view.HapticFeedbackConstants.VIRTUAL_KEY
        )
    }

    // =====================================================================
    // スライドの記録バー（§4.5）と紙面への戻り（§5.2）
    // =====================================================================

    private fun refreshRecordBar() {
        val t = currentTab
        val loc = t?.loc
        val book = loc?.bookId
        val code = loc?.code
        if (t == null || loc?.kind != Kind.SLIDE || book == null || code == null || Codes.split(code) == null) {
            recordBar.visibility = View.GONE
            return
        }
        recordRow.removeAllViews()
        recordRow.addView(TextView(this).apply {
            text = Codes.label(book, code)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(4.dp(), 0, 10.dp(), 0)
        })
        store.subsOf(code).forEach { sub -> recordRow.addView(markChip(book, code, sub)) }
        val n = store.subCounts[code]?.first ?: 0
        recordRow.addView(chip("小問−") { store.setSubCount(code, if (n <= 2) 0 else n - 1); broadcastProgress(); refreshBars() })
        recordRow.addView(chip("小問＋") { store.setSubCount(code, if (n < 2) 2 else n + 1); broadcastProgress(); refreshBars() })
        recordRow.addView(chip("紙面へ") { backToViewer(t, book, code) })
        recordBar.visibility = View.VISIBLE
    }

    private fun backToViewer(t: Tab, book: String, code: String) {
        val cp = store.codePages[code]?.takeIf { !it.deleted }
        if (cp != null) { routeOpen(Urls.viewer(book, cp.page), t); return }
        toast("この問題の紙面ページはまだ分かりません（紙面の問題アイコンから開くと覚えます）")
        val origin = tabs.firstOrNull { it.state.id == t.originTabId && it.loc.kind == Kind.VIEWER && it.loc.bookId == book }
        if (origin != null) { selectTab(tabs.indexOf(origin)); return }
        routeOpen(Urls.viewer(book), t)
    }

    // =====================================================================
    // ページ別問題パネル（§5.3）
    // =====================================================================

    private fun setPanel(open: Boolean) {
        if (open && currentTab?.loc?.kind != Kind.VIEWER) { toast("紙面のタブで使えます"); return }
        panelOpen = open
        panelButton.setBackgroundColor(if (open) 0x44FFFFFF else Color.TRANSPARENT)
        refreshPanel()
    }

    private fun refreshPanel() {
        val loc = currentTab?.loc
        val book = loc?.bookId
        val left = loc?.printPage
        if (!panelOpen || loc?.kind != Kind.VIEWER || book == null || left == null) {
            panel.visibility = View.GONE
            return
        }
        panel.visibility = View.VISIBLE
        panelList.removeAllViews()
        val header = row()
        header.addView(TextView(this).apply {
            text = "${Books.short(book)}  p.$left–${left + 1}"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(barButton("×") { setPanel(false) })
        panelList.addView(header)

        val codes = store.codesOnSpread(book, left)
        if (codes.isEmpty()) {
            panelList.addView(TextView(this).apply {
                text = "この見開きの問題はまだ登録されていません。\n紙面の赤い本アイコンからスライドを開くと自動で登録されます。"
                textSize = 13f
                setPadding(0, 6.dp(), 0, 6.dp())
            })
        }
        codes.forEach { code ->
            panelList.addView(TextView(this).apply {
                text = Codes.shortLabel(book, code)
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, 10.dp(), 0, 0)
                setTextColor(toolbarColor)
                setOnClickListener { openProblem(book, code) }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage("${Codes.label(book, code)} をこの見開きから外しますか？（記録は残ります）")
                        .setPositiveButton("外す") { _, _ -> store.deleteCodePage(code); refreshPanel() }
                        .setNegativeButton("やめる", null).show()
                    true
                }
            })
            val r = row()
            store.subsOf(code).forEach { sub -> r.addView(markChip(book, code, sub)) }
            panelList.addView(hScroll(r))
        }

        // 推定の候補（1タップで追加）
        val letter = prefs.lastLetter(book) ?: store.typesFor(book).firstOrNull()?.letter
        val guesses = letter?.let { store.guessCodesOnSpread(book, left, it) }.orEmpty()
        if (guesses.isNotEmpty()) {
            panelList.addView(TextView(this).apply { text = "この見開きにありそうな問題"; textSize = 13f; setPadding(0, 12.dp(), 0, 0) })
            val gr = row()
            guesses.forEach { c -> gr.addView(chip(Codes.shortLabel(book, c) + "?") { store.putCodePage(c, book, left); refreshPanel() }) }
            panelList.addView(hScroll(gr))
        }

        val add = chip("＋ 問題を追加") {
            val lastOnSpread = codes.lastOrNull()?.let { Codes.split(it) }
            val init = lastOnSpread?.let { Codes.build(it.prefix, it.letter, it.number + 1) }
            jumpBoard(pick = true, initBook = book, initCode = init, title = "この見開きに問題を追加") { b, code, subs ->
                store.putCodePage(code, b, left)
                if ((store.subCounts[code]?.first ?: 0) != subs) store.setSubCount(code, subs)
                broadcastProgress()
                refreshPanel()
            }
        }
        (add.layoutParams as LinearLayout.LayoutParams).topMargin = 14.dp()
        panelList.addView(add)
    }

    // =====================================================================
    // 復習リスト（§5.4）・進捗一覧
    // =====================================================================

    private fun reviewDialog() {
        val items = store.reviewItems()
        if (items.isEmpty()) {
            AlertDialog.Builder(this).setTitle("復習リスト")
                .setMessage("復習する問題はありません。❌ や 🔺 を付けた問題が、解き直す日に出てきます。")
                .setPositiveButton("OK", null).show()
            return
        }
        val today = LocalDate.now()
        val labels = items.map { item ->
            val r = item.record
            val last = r.entries.last()
            val head = if (!item.due.isAfter(today)) "【今日】" else "（${item.due.monthValue}/${item.due.dayOfMonth}）"
            "$head ${Codes.label(r.material, r.number)}${r.sub}   ${last.mark}${store.shortDate(last.date)}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("復習リスト（今日 ${items.count { !it.due.isAfter(today) }} 問）")
            .setItems(labels) { _, i -> openProblem(items[i].record.material, items[i].record.number) }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun progressListDialog() {
        val list = store.liveProblems()
        if (list.isEmpty()) {
            AlertDialog.Builder(this).setTitle("進捗")
                .setMessage("まだ記録がありません。スライドの記録バーか、紙面の「問」パネルで ⭕🔺❌ を付けてください。")
                .setPositiveButton("OK", null).show()
            return
        }
        val sorted = list.sortedWith(compareBy({ store.isLegacy(it) }, { it.material }, { it.number }, { it.sub }))
        val labels = sorted.map { r ->
            val hist = r.entries.asReversed().take(5).joinToString(" ") { it.mark + store.shortDate(it.date) }
            val name = if (store.isLegacy(r)) "（旧）${r.material} ${r.number}${r.sub}" else Codes.label(r.material, r.number) + r.sub
            "$name\n　$hist"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("進捗一覧")
            .setItems(labels) { _, i ->
                val r = sorted[i]
                if (!store.isLegacy(r)) openProblem(r.material, r.number)
                else store.livePins().firstOrNull { it.material == r.material && it.number == r.number }
                    ?.url?.takeIf { it.isNotBlank() }?.let { routeOpen(it, currentTab) }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    // =====================================================================
    // 層B: 紙面上の進捗ボタン（progress.js との通信）
    // =====================================================================

    private fun onBridgeMessage(tab: Tab, data: String, proxy: JavaScriptReplyProxy) {
        val m = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (tab.proxies.none { it === proxy }) tab.proxies += proxy
        when (m.optString("t")) {
            "hello" -> post(proxy, store.progressState(pinMode))
            "pinAt" -> if (currentTab === tab) placePin(tab, m)
            "tap" -> {
                tab.lastTap = m
                tab.lastTapAt = System.currentTimeMillis()
                val pend = tab.pendingIcon
                if (pend != null && System.currentTimeMillis() - pend.third < 4000) {
                    tab.pendingIcon = null
                    learnIconPin(tab, pend.first, pend.second)
                }
            }
            "mark" -> {
                val id = m.optString("id")
                val pin = store.pins[m.optString("pinId")]
                val mark = m.optString("mark")
                if (id.contains("|")) {
                    val parts = id.split("|")
                    store.addMark(id, parts.getOrElse(0) { "" }, parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" }, mark)
                } else if (pin != null) {
                    store.markCode(pin.material, pin.number, id.removePrefix(pin.number), mark)
                } else {
                    // ページ内リンクから見つけた問題（ボタン未保存）
                    val code = m.optString("code")
                    val book = tab.loc.bookId
                    if (code.isNotBlank() && book != null) store.markCode(book, code, id.removePrefix(code), mark)
                }
                broadcastProgress(); refreshBars()
                celebrate(mark, null)
            }
            "undo" -> { store.undoMark(m.optString("id")); broadcastProgress(); refreshBars() }
            "pinEdit" -> store.pins[m.optString("pinId")]?.let { editPin(it) }
            "diag" -> diagResults?.put(m.optJSONObject("data") ?: JSONObject())
            "openSlide" -> {
                val p = store.pins[m.optString("pinId")]
                val code = m.optString("code")
                val book = tab.loc.bookId
                if (p != null && Codes.split(p.number) != null) openProblem(p.material, p.number)
                else if (code.isNotBlank() && book != null) openProblem(book, code)
            }
        }
    }

    @SuppressLint("RequiresFeature")
    private fun post(proxy: JavaScriptReplyProxy, msg: String) {
        runCatching { proxy.postMessage(msg) }
    }

    private fun broadcastProgress() {
        if (!prefs.layerOverlay) return
        val s = store.progressState(pinMode)
        tabs.forEach { t -> t.proxies.toList().forEach { post(it, s) } }
    }

    private fun setPinMode(on: Boolean) {
        if (on && currentTab?.proxies.isNullOrEmpty()) {
            toast("このページでは進捗ボタンを使えません（紙面のタブで使ってください）")
            return
        }
        pinMode = on
        pinBar.visibility = if (on) View.VISIBLE else View.GONE
        pinButton?.setBackgroundColor(if (on) 0x44FFFFFF else Color.TRANSPARENT)
        val msg = JSONObject().put("t", "mode").put("pinMode", on).toString()
        tabs.forEach { t -> t.proxies.toList().forEach { post(it, msg) } }
    }

    private fun placePin(tab: Tab, req: JSONObject) {
        val loc = tab.loc
        val book = loc.bookId ?: currentBookId()
        val last = Codes.split(prefs.lastPinCode)
        val init = last?.let { Codes.build(it.prefix, it.letter, it.number + 1) }
        jumpBoard(pick = true, initBook = book, initCode = init, title = "進捗ボタンを置く") { b, code, subs ->
            store.putPin(Pin(
                UUID.randomUUID().toString(), b, code, listOf(""),
                req.optString("url"), req.optString("page"),
                (req.optJSONObject("anchor") ?: JSONObject()).toString(),
                req.optDouble("x"), req.optDouble("y"), 0,
            ))
            if ((store.subCounts[code]?.first ?: 0) != subs) store.setSubCount(code, subs)
            val page = loc.printPage
            if (page != null && loc.bookId == b) store.putCodePage(code, b, page)
            prefs.lastPinCode = code
            broadcastProgress()
            refreshBars()
        }
    }

    private fun editPin(p: Pin) {
        AlertDialog.Builder(this)
            .setTitle(if (Codes.split(p.number) != null) Codes.label(p.material, p.number) else "${p.material} ${p.number}")
            .setItems(arrayOf("番号を変える", "ボタンを削除（記録は残る）")) { _, i ->
                when (i) {
                    0 -> jumpBoard(
                        pick = true, initBook = p.material.takeIf { it.startsWith("S") },
                        initCode = p.number.takeIf { Codes.split(it) != null }, title = "番号を変える",
                    ) { b, code, subs ->
                        p.material = b; p.number = code
                        store.putPin(p)
                        if ((store.subCounts[code]?.first ?: 0) != subs) store.setSubCount(code, subs)
                        broadcastProgress()
                    }
                    1 -> { store.deletePin(p.id); broadcastProgress() }
                }
            }.show()
    }

    // =====================================================================
    // しおり（教材ごとに5色。紙面の見開きに挟む）
    // =====================================================================

    private val shioriColors = intArrayOf(
        0xFFE53935.toInt(), 0xFFFB8C00.toInt(), 0xFFFDD835.toInt(), 0xFF43A047.toInt(), 0xFF1E88E5.toInt(),
    )
    private val shioriNames = arrayOf("赤", "橙", "黄", "緑", "青")

    /** 色付きのチップ（しおり用） */
    private fun colorChip(label: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(14.dp(), 8.dp(), 14.dp(), 8.dp())
        setTextColor(if (color == shioriColors[2]) 0xFF3A3000.toInt() else Color.WHITE)
        background = GradientDrawable().apply { cornerRadius = 18.dp().toFloat(); setColor(color) }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, 4.dp(), 6.dp(), 4.dp()) }
        setOnClickListener { onClick() }
    }

    /** 今のタブで「挟む」先の見開き。紙面ならそのページ、問題ならその問題の紙面 */
    private fun shioriTarget(t: Tab): Pair<String, Int>? {
        val loc = t.loc
        val book = loc.bookId ?: return null
        return when (loc.kind) {
            Kind.VIEWER -> loc.printPage?.let { book to it }
            Kind.SLIDE -> {
                val code = loc.code
                val cp = code?.let { store.codePages[it] }?.takeIf { !it.deleted }
                if (cp != null) book to cp.page
                else tabs.firstOrNull { it.state.id == t.originTabId }?.loc
                    ?.takeIf { it.kind == Kind.VIEWER && it.bookId == book }?.printPage?.let { book to it }
            }
            else -> null
        }
    }

    private fun shioriDialog(initBook: String? = null) {
        val t = currentTab ?: return
        val target = shioriTarget(t)
        var book = initBook ?: target?.first ?: currentBookId() ?: prefs.recentBooks.firstOrNull() ?: Books.list.first().id
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16.dp(), 4.dp(), 16.dp(), 8.dp()) }
        lateinit var dialog: AlertDialog

        fun build() {
            box.removeAllViews()
            val br = row()
            (prefs.recentBooks + Books.list.map { it.id }).distinct().filter { Books.find(it) != null }.forEach { id ->
                br.addView(chip(Books.short(id), id == book) { book = id; build() })
            }
            box.addView(hScroll(br))
            val here = target?.takeIf { it.first == book }?.second
            box.addView(TextView(this).apply {
                textSize = 14f
                setPadding(2.dp(), 8.dp(), 0, 6.dp())
                text = when {
                    here != null && t.loc.kind == Kind.SLIDE -> "この問題の紙面: p.$here–${here + 1}"
                    here != null -> "表示中: p.$here–${here + 1}"
                    t.loc.kind == Kind.SLIDE && t.loc.bookId == book -> "この問題の紙面ページがまだ分かりません（紙面から問題を開くと覚えます）"
                    else -> "この教材の紙面を開くと、そのページに挟めます"
                }
            })
            store.shioriOf(book).forEachIndexed { i, h ->
                val r = row().apply { setPadding(0, 2.dp(), 0, 2.dp()) }
                r.addView(colorChip(shioriNames[i], shioriColors[i]) {
                    if (h != null) { dialog.dismiss(); routeOpen(Urls.viewer(book, h.page), t) }
                    else if (here != null) { store.putShiori(book, i, here); toast("${shioriNames[i]}のしおりを p.$here に挟みました"); build() }
                })
                r.addView(TextView(this).apply {
                    text = h?.let { "p.${it.page}–${it.page + 1}" } ?: "（空き）"
                    textSize = 15f
                    setPadding(8.dp(), 0, 8.dp(), 0)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (h != null) r.addView(chip("開く") { dialog.dismiss(); routeOpen(Urls.viewer(book, h.page), t) })
                if (here != null && h?.page != here) {
                    r.addView(chip(if (h == null) "ここに挟む" else "挟み直す") {
                        store.putShiori(book, i, here)
                        toast("${shioriNames[i]}のしおりを p.$here に挟みました")
                        build()
                    })
                }
                if (h != null) r.addView(chip("外す") { store.removeShiori(book, i); build() })
                box.addView(r)
            }
        }
        build()
        dialog = AlertDialog.Builder(this)
            .setTitle("しおり")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("閉じる", null)
            .create()
        dialog.show()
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
        m.add(0, 1, 0, "タブ名を変更")
        m.add(0, 2, 1, "タブを閉じる")
        m.add(0, 3, 2, "進捗一覧")
        m.add(0, 12, 2, "しおり")
        m.add(0, 4, 3, "このページを共有")
        m.add(0, 5, 4, "再読み込み")
        m.add(0, 6, 5, "本棚へ")
        m.add(0, 7, 6, "スリープ防止").setCheckable(true).isChecked = store.getBool("keepScreenOn")
        m.add(0, 8, 7, "全画面表示").setCheckable(true).isChecked = store.getBool("fullscreen")
        m.add(0, 10, 9, "画面の向き…")
        m.add(0, 11, 10, "設定…")
        popup.setOnMenuItemClickListener { item ->
            val tab = currentTab
            when (item.itemId) {
                1 -> tab?.let { renameTabDialog(it) }
                2 -> tab?.let { closeTab(it) }
                3 -> progressListDialog()
                12 -> shioriDialog()
                4 -> tab?.let { shareText("${it.state.title}\n${it.url}") }
                5 -> tab?.web?.reload()
                6 -> routeOpen(Urls.SHELF, tab)
                7 -> { store.setSetting("keepScreenOn", !store.getBool("keepScreenOn")); applySettings() }
                8 -> { store.setSetting("fullscreen", !store.getBool("fullscreen")); applySettings() }
                10 -> orientationDialog()
                11 -> settingsDialog()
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
    }

    private fun onOff(b: Boolean) = if (b) "ON" else "OFF"

    private fun settingsDialog() {
        val syncStatus = when {
            !sync.enabled -> "未設定"
            prefs.lastSyncAt == 0L -> "設定済み（未同期）"
            else -> "最終 " + SimpleDateFormat("M/d HH:mm", Locale.JAPAN).format(Date(prefs.lastSyncAt))
        }
        val items = arrayOf(
            "起動時の指紋ロック: " + onOff(prefs.appLock),
            "オンライン保存（同期）: $syncStatus",
            "ログイン切れの記録",
            "記録したときの演出: " + onOff(store.getBool("celebrate", true)),
            "アップデート（現在 b${BuildConfig.VERSION_CODE}）…",
            "開発者設定（ページへの介入）…",
            "このアプリについて",
        )
        AlertDialog.Builder(this)
            .setTitle("設定")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> toggleAppLock()
                    1 -> syncDialog()
                    2 -> loginLogDialog()
                    3 -> { store.setSetting("celebrate", !store.getBool("celebrate", true)); settingsDialog() }
                    4 -> updateDialog()
                    5 -> developerDialog()
                    6 -> AlertDialog.Builder(this).setTitle(getString(R.string.app_name))
                        .setMessage("バージョン ${BuildConfig.VERSION_NAME}\n\nエスビューア（sviewer.jp）を表示する個人用ブラウザです。教材の取得・表示は公式サイトのまま行います。\n\n公式の書き込みは端末内に保存されている可能性があります。機種変更の際は、公式の本棚の「設定 → データの移行」も行ってください。")
                        .setPositiveButton("OK", null).show()
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    // =====================================================================
    // アプリ内アップデート（GitHub リリース）
    // =====================================================================

    private val io by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    private fun maybeAutoCheckUpdate() {
        if (!prefs.autoUpdateCheck) return
        if (System.currentTimeMillis() - prefs.lastUpdateCheck < 12 * 3_600_000L) return
        checkUpdate(silent = true)
    }

    private fun checkUpdate(silent: Boolean) {
        val token = CredentialStore.loadToken(this)
        if (!silent) toast("確認しています…")
        io.execute {
            val res = runCatching { Updater.latest(token) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                prefs.lastUpdateCheck = System.currentTimeMillis()
                res.onFailure { if (!silent) toast("確認できませんでした: ${it.message}") }
                res.onSuccess { r ->
                    if (r == null || r.code <= BuildConfig.VERSION_CODE) {
                        if (!silent) toast("最新です（b${BuildConfig.VERSION_CODE}）")
                        return@onSuccess
                    }
                    AlertDialog.Builder(this)
                        .setTitle("新しいバージョン ${r.tag}")
                        .setMessage("現在: b${BuildConfig.VERSION_CODE}\n\n" + r.notes.take(800))
                        .setPositiveButton("更新する") { _, _ -> downloadAndInstall(r, token) }
                        .setNegativeButton("あとで", null)
                        .show()
                }
            }
        }
    }

    private fun downloadAndInstall(r: Updater.Release, token: String?) {
        if (!Updater.ensureInstallPermission(this)) {
            suppressLockOnce = true
            toast("「この提供元のアプリを許可」を ON にしてから、もう一度「更新する」を押してください")
            return
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val dlg = AlertDialog.Builder(this).setTitle("ダウンロード中 ${r.tag}")
            .setView(padded(bar)).setCancelable(false).show()
        io.execute {
            val res = runCatching { Updater.download(this, r, token) { p -> runOnUiThread { bar.progress = p } } }
            runOnUiThread {
                dlg.dismiss()
                res.onSuccess { apk ->
                    persistTabs()
                    CookieManager.getInstance().flush()
                    sync.flushIfDirty()
                    suppressLockOnce = true
                    Updater.install(this, apk)
                }
                res.onFailure { toast("ダウンロードできませんでした: ${it.message}") }
            }
        }
    }

    private fun updateDialog() {
        val hasToken = CredentialStore.loadToken(this) != null
        val items = arrayOf(
            "今すぐ確認",
            "GitHub トークン（" + (if (hasToken) "設定済み" else "不要: リポジトリが公開のため") + "）",
            "起動時に自動で確認: " + onOff(prefs.autoUpdateCheck),
        )
        AlertDialog.Builder(this)
            .setTitle("アップデート（現在 b${BuildConfig.VERSION_CODE}）")
            .setItems(items) { _, i ->
                when (i) {
                    0 -> checkUpdate(silent = false)
                    1 -> tokenDialog()
                    2 -> { prefs.autoUpdateCheck = !prefs.autoUpdateCheck; updateDialog() }
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun tokenDialog() {
        val input = EditText(this).apply {
            hint = "github_pat_…"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "リポジトリが公開なら不要です。非公開に戻した場合だけ設定してください。\n" +
                    "GitHub の Settings → Developer settings → Fine-grained tokens で、" +
                    "対象を chart-viewer だけ、権限を Contents: Read-only にしたトークンを作って貼り付けてください。" +
                    "端末内だけに暗号化して保存します。"
                textSize = 13f
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("GitHub トークン")
            .setView(padded(box))
            .setPositiveButton("保存して確認") { _, _ ->
                val t = input.text.toString().trim()
                if (t.isEmpty()) { toast("トークンを貼り付けてください"); return@setPositiveButton }
                CredentialStore.saveToken(this, t)
                checkUpdate(silent = false)
            }
            .apply {
                if (CredentialStore.loadToken(this@MainActivity) != null) setNeutralButton("削除") { _, _ ->
                    CredentialStore.clearToken(this@MainActivity); toast("削除しました")
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun loginLogDialog() {
        val fmt = SimpleDateFormat("M/d HH:mm", Locale.JAPAN)
        val lines = prefs.loginLog.mapNotNull { s ->
            val nums = s.split(",").mapNotNull { it.toLongOrNull() }
            if (nums.size != 2) return@mapNotNull null
            val h = (nums[1] - nums[0]) / 3_600_000
            "${fmt.format(Date(nums[0]))} → ${fmt.format(Date(nums[1]))}（${h / 24}日${h % 24}時間）"
        }
        val now = if (prefs.loggedInSince > 0) "現在のログイン: ${fmt.format(Date(prefs.loggedInSince))} から\n\n" else ""
        AlertDialog.Builder(this)
            .setTitle("ログイン切れの記録")
            .setMessage(now + (if (lines.isEmpty()) "まだ記録はありません。" else "ログインしてから切れるまで:\n" + lines.joinToString("\n")))
            .setPositiveButton("OK", null).show()
    }

    /** 層B・層C の切り替えと、層C に属する機能 */
    private fun developerDialog() {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += ("層B 紙面上の進捗ボタン: " + onOff(prefs.layerOverlay)) to {
            confirmLayer("層B（紙面上の進捗ボタン）", prefs.layerOverlay) {
                prefs.layerOverlay = !prefs.layerOverlay; restartForLayer()
            }
        }
        items += ("層C 公式の動きを変える: " + onOff(prefs.layerModify)) to {
            confirmLayer("層C（カスタムCSS/JS・自動ログイン）", prefs.layerModify) {
                prefs.layerModify = !prefs.layerModify; developerDialog()
            }
        }
        if (prefs.layerModify) {
            items += ("　Googleで自動再ログイン: " + onOff(prefs.googleAutoLogin)) to {
                prefs.googleAutoLogin = !prefs.googleAutoLogin; developerDialog()
            }
            items += ("　公式ツールバーを隠す（目次・教材連携・前へ/次へをアプリ側に）: " + onOff(prefs.hideOfficialToolbar)) to {
                prefs.hideOfficialToolbar = !prefs.hideOfficialToolbar
                restartForLayer()
            }
            items += "　カスタムCSS" to { codeDialog("カスタムCSS", "customCss", "例: .header{display:none}") }
            items += "　カスタムJS" to { codeDialog("カスタムJS", "customJs", "ページ読み込み時に1回実行されます") }
            items += ("　数研アカウントのID・パスワード（" + (if (CredentialStore.has(this)) "登録済み" else "未登録") + "）") to { credentialsDialog() }
            items += ("　数研アカウントで自動入力: " + onOff(prefs.autoLogin)) to { toggleAutoLogin() }
        }
        if (prefs.layerOverlay) items += "紙面ボタンの診断（表示されないとき）" to { diagDialog() }
        items += "問題と紙面ページの対応をリセット（ずれているとき）" to {
            AlertDialog.Builder(this)
                .setMessage("覚えた「問題 → 紙面ページ」の対応（${store.codePages.values.count { !it.deleted }} 件）を消します。記録（⭕🔺❌）としおりは残ります。紙面の問題アイコンから問題を開くと、また覚えます。")
                .setPositiveButton("リセット") { _, _ ->
                    store.codePages.keys.toList().forEach { store.deleteCodePage(it) }
                    refreshBars(); toast("リセットしました")
                }
                .setNegativeButton("やめる", null).show()
        }
        items += "ログアウト（Cookie削除）" to { logoutDialog() }
        AlertDialog.Builder(this)
            .setTitle("開発者設定")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("閉じる", null)
            .show()
    }

    /** 紙面に記録が出ないときの手がかり。結果をコピーして送ってもらう */
    private fun diagDialog() {
        val t = currentTab ?: return
        val arr = org.json.JSONArray()
        diagResults = arr
        val req = JSONObject().put("t", "diag").toString()
        t.proxies.toList().forEach { post(it, req) }
        toast("調べています…")
        root.postDelayed({
            diagResults = null
            val loc = t.loc
            val book = loc.bookId
            val sb = StringBuilder()
            sb.append("アプリ b${BuildConfig.VERSION_CODE} / 層B ${onOff(prefs.layerOverlay)}\n")
            sb.append("document-start ${WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)} / ")
            sb.append("通信 ${WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)}\n")
            sb.append("画面 ${loc.kind} ${Books.short(book)} p.${loc.printPage}\n")
            sb.append("スクリプトが動いているフレーム ${t.proxies.size}\n")
            sb.append("保存済みボタン（この教材） ${store.livePins().count { it.material == book }}\n")
            sb.append("最後の学習: $lastLearnNote\n")
            sb.append("最後のタップ: " + (if (t.lastTapAt > 0) "${(System.currentTimeMillis() - t.lastTapAt) / 1000} 秒前" else "なし") + "\n")
            for (i in 0 until arr.length()) sb.append("\n[フレーム${i + 1}] ").append(arr.optJSONObject(i)?.toString(1) ?: "")
            val text = sb.toString()
            AlertDialog.Builder(this)
                .setTitle("紙面ボタンの診断")
                .setMessage(text.take(3500))
                .setPositiveButton("コピー") { _, _ ->
                    getSystemService(android.content.ClipboardManager::class.java)
                        ?.setPrimaryClip(android.content.ClipData.newPlainText("diag", text))
                    toast("コピーしました")
                }
                .setNegativeButton("閉じる", null)
                .show()
        }, 1500)
    }

    private fun confirmLayer(name: String, isOn: Boolean, action: () -> Unit) {
        if (isOn) { action(); return }
        AlertDialog.Builder(this)
            .setTitle("$name を ON にしますか？")
            .setMessage("公式ページに独自の表示や動作を加えます。エスビューアの利用規約はソフトウェアの改変を禁じており、これが改変に当たるかは数研出版に確認できていません。自己責任で、本人の端末内でのみ使ってください。")
            .setPositiveButton("ON にする") { _, _ -> action() }
            .setNegativeButton("やめる", null)
            .show()
    }

    private fun restartForLayer() {
        persistTabs()
        toast("反映のため画面を作り直します")
        recreate()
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
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(id); addView(pw)
            addView(TextView(this@MainActivity).apply {
                text = "Googleログインを使う場合は不要です。端末内だけに暗号化して保存します。"
                textSize = 12f
            })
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
                toast("保存しました")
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
        developerDialog()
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
                toast("再読み込み後に反映されます")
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
            .setMessage("Cookie・サイトのデータを削除します。ブックマーク・進捗は残ります。")
            .setView(padded(alsoCred))
            .setPositiveButton("ログアウト") { _, _ ->
                if (alsoCred.isChecked) { CredentialStore.clear(this); prefs.autoLogin = false }
                prefs.lastAutoLoginAt = System.currentTimeMillis()
                prefs.resumeUrl = null
                CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
                WebStorage.getInstance().deleteAllData()
                tabs.forEachIndexed { i, t ->
                    t.web.clearCache(true)
                    t.web.clearHistory()
                    t.screens.clear(); t.forward.clear()
                    if (i == current) { t.loaded = true; t.web.loadUrl(Urls.SHELF) } else t.loaded = false
                }
                toast("ログアウトしました")
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }
}
