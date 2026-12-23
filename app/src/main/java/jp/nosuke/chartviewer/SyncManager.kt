package jp.nosuke.chartviewer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * §9 オンライン保存。
 *
 * 方式: Android の「ファイル選択（Storage Access Framework）」でユーザーが選んだ1つのJSONファイルを
 * 同期先にする。保存先に Google ドライブを選べば、サーバーも OAuth 設定も不要で
 * 機種変更時に復元できる（ドライブ上の通常ファイルなので、他から進捗を読むこともできる）。
 *
 * - ローカル（Store）が正。変更後 3 秒で「読む → マージ → 書く」を行う。
 * - 開いているページだけの変化は 30 秒まとめる（めくるたびに通信しない）。アプリが裏に回るときは待たずに送る。
 * - 失敗したら dirty フラグを残し、次の変更・アプリ復帰・ネットワーク回復時に再送する。
 * - 競合はレコード単位の last-write-wins（Store.mergeFrom）。
 */
class SyncManager(
    private val context: Context,
    private val store: Store,
    private val prefs: AppPrefs,
) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var running = false
    private var again = false

    /** マージで取り込んだ分類を通知する（UI更新用） */
    var onMerged: ((Set<String>) -> Unit)? = null
    var onStatus: ((String) -> Unit)? = null

    private var scheduled = false
    private var closed = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val uploadTask = Runnable { scheduled = false; syncNow() }

    val enabled get() = prefs.syncUri != null

    fun register() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { if (!closed && prefs.syncDirty) syncNow() }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb); networkCallback = cb }
    }

    /**
     * 画面が破棄されたら、新しい同期を始めないようにする（古いデータを持ったまま動き続けないように）。
     * 終了の直前に始まった送信は最後まで行うが、端末の保存ファイルには触らない。
     */
    fun close() {
        closed = true
        main.removeCallbacks(uploadTask)
        networkCallback?.let { cb ->
            runCatching { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        if (!running) io.shutdown()
    }

    fun scheduleUpload() {
        if (!enabled || closed) return
        prefs.syncDirty = true
        main.removeCallbacks(uploadTask)
        scheduled = true
        main.postDelayed(uploadTask, 3000)
    }

    /** 急がない変更（開いているページなど）。すでに予定があればそれに任せる */
    fun scheduleLazyUpload() {
        if (!enabled || closed) return
        prefs.syncDirty = true
        if (scheduled) return
        scheduled = true
        main.postDelayed(uploadTask, 30_000)
    }

    fun flushIfDirty() {
        if (enabled && prefs.syncDirty) {
            main.removeCallbacks(uploadTask)
            scheduled = false
            syncNow()
        }
    }

    /** main スレッドから呼ぶ */
    fun syncNow(onDone: ((Boolean) -> Unit)? = null) {
        if (closed) return
        val uri = prefs.syncUri ?: run { onDone?.invoke(false); return }
        if (running) { again = true; onDone?.invoke(false); return }
        running = true
        io.execute {
            val remoteText = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }
            // 読み解きは重いので、画面を止めないようここ（裏のスレッド）で済ませる
            val remote = remoteText.getOrNull()?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            main.post {
                if (remoteText.isFailure) {
                    finish(false, "同期先を読めませんでした（オフライン？）", onDone)
                    return@post
                }
                val changed = if (remote == null) emptySet() else
                    runCatching { store.mergeFrom(remote) }.getOrDefault(emptySet())
                if (changed.isNotEmpty() && !closed) {
                    store.save(notify = false)
                    store.flush()
                    onMerged?.invoke(changed)
                }
                val out = store.toJson()
                io.execute {
                    val ok = runCatching { write(uri, out.toString()) }.isSuccess
                    main.post {
                        finish(ok, if (ok) "同期しました" else "同期先に書き込めませんでした", onDone)
                    }
                }
            }
        }
    }

    private fun write(uri: android.net.Uri, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val os = runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: context.contentResolver.openOutputStream(uri, "w")
            ?: error("openOutputStream failed")
        os.use { it.write(bytes) }
    }

    private fun finish(ok: Boolean, msg: String, onDone: ((Boolean) -> Unit)?) {
        running = false
        if (closed) { io.shutdown(); return }
        if (ok) {
            prefs.syncDirty = false
            prefs.lastSyncAt = System.currentTimeMillis()
        }
        onStatus?.invoke(msg)
        onDone?.invoke(ok)
        if (again) { again = false; scheduleUpload() }
    }
}
