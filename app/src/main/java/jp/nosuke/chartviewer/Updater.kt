package jp.nosuke.chartviewer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * アプリ内アップデート。
 * GitHub Actions が push のたびに作るリリース（タグ "b<versionCode>"、APK 添付）を確認し、
 * 自分より新しければ APK をダウンロードしてインストール画面を出す。
 * リポジトリが private なので、読み取り専用の GitHub トークンが要る（端末内に暗号化して保存）。
 */
object Updater {
    private const val REPO = "true-nosuke/chart-viewer"
    private const val API = "https://api.github.com/repos/$REPO"

    data class Release(val code: Int, val tag: String, val notes: String, val assetUrl: String, val size: Long)

    private fun open(url: String, token: String?, accept: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Accept", accept)
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (!token.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $token")
        }

    /** 最新リリース。無ければ null。通信・認証エラーは例外（メッセージは日本語） */
    fun latest(token: String?): Release? {
        val c = open("$API/releases/latest", token, "application/vnd.github+json")
        try {
            when (c.responseCode) {
                200 -> {}
                401 -> error("トークンが正しくありません（期限切れの可能性）")
                403 -> error("GitHub に断られました（トークンの権限か回数制限）")
                404 -> error(if (token.isNullOrBlank()) "トークンが未設定です" else "リリースが見つかりません（トークンの対象リポジトリを確認）")
                else -> error("GitHub の応答 ${c.responseCode}")
            }
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = o.optString("tag_name")
            val code = tag.removePrefix("b").toIntOrNull() ?: return null
            val assets = o.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) {
                    return Release(code, tag, o.optString("body"), a.getString("url"), a.optLong("size"))
                }
            }
            return null
        } finally {
            c.disconnect()
        }
    }

    /** APK を cache/updates/ に保存する。GitHub は保存先へリダイレクトするので、2回目はトークンを付けない */
    fun download(context: Context, r: Release, token: String?, onProgress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val dest = File(dir, "chart-viewer-${r.tag}.apk")
        var c = open(r.assetUrl, token, "application/octet-stream").apply { instanceFollowRedirects = false }
        if (c.responseCode in 300..399) {
            val loc = c.getHeaderField("Location") ?: error("ダウンロード先が分かりません")
            c.disconnect()
            c = (URL(loc).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 60_000
            }
        }
        try {
            if (c.responseCode != 200) error("ダウンロードに失敗しました（${c.responseCode}）")
            val total = if (c.contentLengthLong > 0) c.contentLengthLong else r.size
            c.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = (done * 100 / total).toInt()
                            if (p != last) { last = p; onProgress(p) }
                        }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        return dest
    }

    /** 「この提供元のアプリを許可」が必要なら設定画面を開いて false を返す */
    fun ensureInstallPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        if (context.packageManager.canRequestPackageInstalls()) return true
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return false
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
