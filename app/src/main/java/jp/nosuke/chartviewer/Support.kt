package jp.nosuke.chartviewer

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

const val HOME_URL = "https://sviewer.jp/"

/** progress.js と通信を許すオリジン */
val SVIEWER_ORIGINS = setOf("https://sviewer.jp", "https://*.sviewer.jp")

/** 端末内だけの設定（同期しない）。 */
class AppPrefs(context: Context) {
    private val sp = context.getSharedPreferences("local", Context.MODE_PRIVATE)

    var syncUri: Uri?
        get() = sp.getString("syncUri", null)?.let(Uri::parse)
        set(v) = sp.edit().putString("syncUri", v?.toString()).apply()

    var syncDirty: Boolean
        get() = sp.getBoolean("syncDirty", false)
        set(v) = sp.edit().putBoolean("syncDirty", v).apply()

    var lastSyncAt: Long
        get() = sp.getLong("lastSyncAt", 0)
        set(v) = sp.edit().putLong("lastSyncAt", v).apply()

    var autoLogin: Boolean
        get() = sp.getBoolean("autoLogin", false)
        set(v) = sp.edit().putBoolean("autoLogin", v).apply()

    var lastAutoLoginAt: Long
        get() = sp.getLong("lastAutoLoginAt", 0)
        set(v) = sp.edit().putLong("lastAutoLoginAt", v).apply()

    /** ログイン画面で「Googleでログイン」を自動で押す（既定ON） */
    var googleAutoLogin: Boolean
        get() = sp.getBoolean("googleAutoLogin", true)
        set(v) = sp.edit().putBoolean("googleAutoLogin", v).apply()

    /** 層B（ページ上に重ねる: 紙面の進捗ボタン）。数研出版の確認が取れるまで既定 OFF */
    var layerOverlay: Boolean
        get() = sp.getBoolean("layerOverlay", false)
        set(v) = sp.edit().putBoolean("layerOverlay", v).apply()

    /** 層C（公式の動きを変える: カスタムCSS/JS・自動クリック・自動入力）。既定 OFF */
    var layerModify: Boolean
        get() = sp.getBoolean("layerModify", false)
        set(v) = sp.edit().putBoolean("layerModify", v).apply()

    /** 層C の中: 公式ツールバーを隠し、目次・教材連携・前へ/次へをアプリ側のボタンにする。既定 OFF */
    var hideOfficialToolbar: Boolean
        get() = sp.getBoolean("hideOfficialToolbar", false)
        set(v) = sp.edit().putBoolean("hideOfficialToolbar", v).apply()

    private fun strList(key: String): MutableList<String> = runCatching {
        val a = org.json.JSONArray(sp.getString(key, "[]")); MutableList(a.length()) { a.getString(it) }
    }.getOrDefault(mutableListOf())

    private fun putStrList(key: String, v: List<String>) =
        sp.edit().putString(key, org.json.JSONArray(v).toString()).apply()

    /** 最近使った教材ID（新しい順） */
    var recentBooks: List<String>
        get() = strList("recentBooks")
        set(v) = putStrList("recentBooks", v.distinct().take(20))

    /** 最近開いた問題（"教材ID|問題コード"、新しい順） */
    var recentCodes: List<String>
        get() = strList("recentCodes")
        set(v) = putStrList("recentCodes", v.distinct().take(10))

    fun touchBook(id: String) { recentBooks = listOf(id) + recentBooks }
    fun touchCode(bookId: String, code: String) { recentCodes = listOf("$bookId|$code") + recentCodes; touchBook(bookId) }

    fun lastLetter(bookId: String): String? = sp.getString("lastLetter_$bookId", null)
    fun setLastLetter(bookId: String, l: String) = sp.edit().putString("lastLetter_$bookId", l).apply()

    var lastPinCode: String
        get() = sp.getString("lastPinCode", "") ?: ""
        set(v) = sp.edit().putString("lastPinCode", v).apply()

    var lastSubCount: Int
        get() = sp.getInt("lastSubCount", 0)
        set(v) = sp.edit().putInt("lastSubCount", v).apply()

    /** §4.1 ログイン切れの記録（"ログイン確認時刻,切れた時刻" 新しい順） */
    var loginLog: List<String>
        get() = strList("loginLog")
        set(v) = putStrList("loginLog", v.take(20))

    /** ログイン済みと最初に確認した時刻（0 = ログイン画面にいる） */
    var loggedInSince: Long
        get() = sp.getLong("loggedInSince", 0)
        set(v) = sp.edit().putLong("loggedInSince", v).apply()

    /** ログイン切れの直前に開いていた URL（ログイン後に戻す） */
    var resumeUrl: String?
        get() = sp.getString("resumeUrl", null)
        set(v) = sp.edit().putString("resumeUrl", v).apply()

    /** 起動時に 12 時間おきにアップデートを確認する */
    var autoUpdateCheck: Boolean
        get() = sp.getBoolean("autoUpdateCheck", true)
        set(v) = sp.edit().putBoolean("autoUpdateCheck", v).apply()

    var lastUpdateCheck: Long
        get() = sp.getLong("lastUpdateCheck", 0)
        set(v) = sp.edit().putLong("lastUpdateCheck", v).apply()

    var appLock: Boolean
        get() = sp.getBoolean("appLock", false)
        set(v) = sp.edit().putBoolean("appLock", v).apply()
}

/**
 * 数研アカウントのID・パスワード。Android Keystore の AES-GCM 鍵で暗号化し、端末内だけに置く（§5.2）。
 * 鍵は端末外に取り出せず、アプリのバックアップ対象からも外している（data_extraction_rules.xml）。
 */
object CredentialStore {
    private const val ALIAS = "chartviewer_credentials"
    private const val PREF = "cred"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun save(context: Context, id: String, password: String) {
        val plain = JSONObject().put("id", id).put("pw", password).toString().toByteArray()
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val enc = Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(c.doFinal(plain), Base64.NO_WRAP)
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString("v", enc).apply()
    }

    fun load(context: Context): Pair<String, String>? = runCatching {
        val enc = context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("v", null)
            ?: return null
        val (iv, ct) = enc.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val o = JSONObject(String(c.doFinal(ct)))
        o.getString("id") to o.getString("pw")
    }.getOrNull()

    // ---- GitHub トークン（アプリ内アップデート用）。同じ鍵で暗号化して端末内に保存 ----

    private const val TOKEN_PREF = "gh_token"

    fun saveToken(context: Context, token: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val enc = Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(c.doFinal(token.toByteArray()), Base64.NO_WRAP)
        context.getSharedPreferences(TOKEN_PREF, Context.MODE_PRIVATE).edit().putString("v", enc).apply()
    }

    fun loadToken(context: Context): String? = runCatching {
        val enc = context.getSharedPreferences(TOKEN_PREF, Context.MODE_PRIVATE).getString("v", null) ?: return null
        val (iv, ct) = enc.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(c.doFinal(ct))
    }.getOrNull()

    fun clearToken(context: Context) =
        context.getSharedPreferences(TOKEN_PREF, Context.MODE_PRIVATE).edit().clear().apply()

    fun has(context: Context) =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).contains("v")

    fun clear(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

/** §4 許可ドメイン。これ以外への画面遷移は既定ブラウザで開く。 */
object Domains {
    private val exact = setOf(
        "sviewer.jp",
        "account.chart.co.jp",
        "www.chart.co.jp",
        "cai-social-login.auth.ap-northeast-1.amazoncognito.com",
        // Google
        "accounts.google.com", "accounts.google.co.jp", "accounts.youtube.com",
        // Apple
        "appleid.apple.com", "idmsa.apple.com",
        // Microsoft
        "login.microsoftonline.com", "login.live.com", "login.microsoft.com", "account.live.com",
    )

    fun allowed(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h in exact || h.endsWith(".sviewer.jp")
    }

    fun isSviewer(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "sviewer.jp" || h.endsWith(".sviewer.jp")
    }

    /** 数研アカウントのログイン画面が出るドメイン（自動入力の対象。Google等には入力しない） */
    fun isSukenLogin(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "account.chart.co.jp" || h.endsWith(".amazoncognito.com")
    }
}

/** §8 ページ内改変（JS/CSS注入）。すべて try/catch で包み、失敗しても公式表示のまま使えるようにする。 */
object Injector {

    private const val DARK_CSS =
        "html{filter:invert(1) hue-rotate(180deg)!important;background:#fff!important}" +
            "img,video,canvas,picture,iframe,[style*=\"background-image\"]" +
            "{filter:invert(1) hue-rotate(180deg)!important}"

    fun styleScript(dark: Boolean, customCss: String): String {
        val css = (if (dark) DARK_CSS else "") + "\n" + customCss
        return """
            (function(){try{
              var css=${JSONObject.quote(css)};
              var s=document.getElementById('cv-style');
              if(!s){s=document.createElement('style');s.id='cv-style';
                (document.head||document.documentElement).appendChild(s);}
              if(s.textContent!==css)s.textContent=css;
            }catch(e){}})();
        """.trimIndent()
    }

    fun customScript(js: String): String =
        "(function(){if(window.__cvCustomDone)return;window.__cvCustomDone=true;try{\n$js\n}catch(e){console.log('cv custom js: '+e)}})();"

    /**
     * ログイン画面の補助。
     * - 「ログイン状態を保持する」系のチェックボックスを自動でONにする。
     * - credentials が渡されたら ID/パスワードを入れ、submit=true なら送信する。
     * ログイン画面がJSで後から描画される場合に備え、最大10秒ほど待つ。
     */
    fun loginScript(credentials: Pair<String, String>?, submit: Boolean): String {
        val id = credentials?.first?.let { JSONObject.quote(it) } ?: "null"
        val pw = credentials?.second?.let { JSONObject.quote(it) } ?: "null"
        return """
            (function(){
              if(window.__cvLogin)return; window.__cvLogin=true;
              var ID=$id, PW=$pw, SUBMIT=${submit};
              function labelText(b){
                var t='';
                var l=b.closest('label'); if(l)t=l.innerText||'';
                if(!t&&b.id){var f=document.querySelector('label[for="'+b.id+'"]'); if(f)t=f.innerText||'';}
                if(!t&&b.parentElement)t=b.parentElement.innerText||'';
                return t;
              }
              function setv(el,v){
                var d=Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value');
                d.set.call(el,v);
                el.dispatchEvent(new Event('input',{bubbles:true}));
                el.dispatchEvent(new Event('change',{bubbles:true}));
              }
              function attempt(n){
                try{
                  var pwf=document.querySelector('input[type=password]');
                  if(!pwf){ if(n<20)setTimeout(function(){attempt(n+1)},500); return; }
                  document.querySelectorAll('input[type=checkbox]').forEach(function(b){
                    if(!b.checked && /ログイン.{0,4}保持|ログインしたまま|次回から|remember|keep me/i.test(labelText(b))) b.click();
                  });
                  if(ID===null)return;
                  var root=pwf.form||document;
                  var idf=root.querySelector('input[type=email],input[autocomplete=username],input[name*=user i],input[name*=mail i],input[name*=login i],input[id*=user i],input[id*=mail i],input[type=text]');
                  if(!idf)return;
                  if(!idf.value)setv(idf,ID);
                  if(!pwf.value)setv(pwf,PW);
                  if(!SUBMIT)return;
                  setTimeout(function(){
                    var btn=root.querySelector('button[type=submit],input[type=submit]');
                    if(!btn){
                      btn=Array.prototype.find.call(document.querySelectorAll('button,input[type=button]'),
                        function(b){return /ログイン|サインイン|log ?in|sign ?in/i.test(b.innerText||b.value||'')});
                    }
                    if(btn)btn.click();
                    else if(pwf.form){ if(pwf.form.requestSubmit)pwf.form.requestSubmit(); else pwf.form.submit(); }
                  },500);
                }catch(e){console.log('cv login: '+e)}
              }
              attempt(0);
            })();
        """.trimIndent()
    }

    /**
     * ログイン画面の「Googleでログイン／Continue with Google」を押す。
     * Google 側のログイン状態（WebView に保存されている）が生きていれば、そのまま本棚まで戻れる。
     * Google のページ自体には何も入力しない。
     */
    const val GOOGLE_CLICK_SCRIPT =
        "(function(){try{var els=document.querySelectorAll('a,button,[role=button],input[type=submit],input[type=button]');" +
            "for(var i=0;i<els.length;i++){var e=els[i];" +
            "var t=(e.innerText||e.value||e.getAttribute('aria-label')||e.title||'').trim();" +
            "if(!t){var im=e.querySelector('img[alt]');if(im)t=im.alt;}" +
            "if(/google/i.test(t)&&/ログイン|サインイン|sign ?in|log ?in|continue|続行|連携/i.test(t)){" +
            "var r=e.getBoundingClientRect();if(r.width>0&&r.height>0){e.click();return 'clicked';}}}" +
            "return 'none';}catch(e){return 'err'}})()"

    /**
     * 層C: 公式ツールバーを CSS で隠す（DOM からは消さない）。
     * 公式のツールバー部品（タブ li.tab_li、#btnUndo/#btnRedo、#toolbarDeploy、img[alt=目次/教材連携/本棚]）の
     * 共通の親をツールバーとみなし、data-cv-toolbar を付けて display:none にする。
     * - スライドの「コンテンツ」「指針」「答」「詳解」や紙面（大きな canvas/画像）を含む要素は、ツールバーとみなさない。
     * - 公式が描き直してもよいよう、見つかるまで・消えたら再度、短い間隔で探し直す。
     * - html に cv-official-tb クラスがあるときは隠さない（アプリの「公式」ボタンで一時表示）。
     * @param hide false なら一時表示（隠す CSS を無効にする）
     */
    fun toolbarScript(hide: Boolean): String = """
        (function(hide){
          try {
            var de = document.documentElement;
            if (hide) de.classList.remove('cv-official-tb'); else de.classList.add('cv-official-tb');
            if (window.__cvTb) { window.__cvTb(); return window.__cvTbStatus || ''; }
            function ensureStyle() {
              if (document.getElementById('cv-tb-style')) return;
              var st = document.createElement('style');
              st.id = 'cv-tb-style';
              st.textContent = 'html:not(.cv-official-tb) [data-cv-toolbar]{display:none!important}';
              (document.head || document.documentElement).appendChild(st);
            }
            var SELS = ['li.tab_li', '#btnUndo', '#btnRedo', '#toolbarDeploy',
              'img[alt="目次"]', 'img[alt="教材連携"]', 'img[alt="本棚へ戻る"]', 'img[alt="本棚"]'];
            var KEEP = /^(指針|答|詳解|コンテンツ)${'$'}/;
            function q(s) { try { return document.querySelector(s); } catch (e) { return null; } }
            function lca(list) {
              var a = list[0];
              outer: for (; a; a = a.parentElement) {
                for (var i = 1; i < list.length; i++) if (!a.contains(list[i])) continue outer;
                return a;
              }
              return null;
            }
            function reason(root) {
              if (!root || root === document.body || root === de) return 'ツールバーの範囲が広すぎる';
              var r = root.getBoundingClientRect();
              if (r.width > innerWidth * 0.5 && r.height > innerHeight * 0.5) return 'ツールバーが大きすぎる';
              var all = root.querySelectorAll('*');
              for (var i = 0; i < all.length; i++) {
                var e = all[i];
                var label = (e.getAttribute('alt') || (e.children.length ? '' : (e.textContent || ''))).trim();
                if (KEEP.test(label)) return '「' + label + '」を含むため隠さない';
                if (e.tagName === 'CANVAS' || e.tagName === 'IMG') {
                  var b = e.getBoundingClientRect();
                  if (b.width * b.height > innerWidth * innerHeight * 0.25) return '紙面を含むため隠さない';
                }
              }
              return '';
            }
            function find() {
              ensureStyle();
              var cur = document.querySelector('[data-cv-toolbar]');
              if (cur && cur.isConnected) return;
              var list = SELS.map(q).filter(Boolean);
              if (list.length < 2) { window.__cvTbStatus = 'ツールバーの部品が見つからない（' + list.length + '）'; return; }
              var root = lca(list), why = reason(root);
              if (why) { window.__cvTbStatus = why; return; }
              root.setAttribute('data-cv-toolbar', '1');
              window.__cvTbStatus = 'hidden';
            }
            window.__cvTb = find;
            find();
            var n = 0;
            (function loop() { find(); n++; setTimeout(loop, n < 20 ? 500 : 2000); })();
            return window.__cvTbStatus || '';
          } catch (e) { return 'error: ' + e; }
        })(${hide});
    """.trimIndent()

    /** 隠れた公式ボタン（img[alt=...]）を JS の click() で押す。見つからなければ "missing" */
    fun clickOfficialScript(alt: String): String =
        "(function(){try{var a=${JSONObject.quote(alt)};" +
            "var e=document.querySelector('img[alt=\"'+a+'\"]');" +
            "if(!e)return 'missing';e.click();return 'ok';}catch(x){return 'error'}})()"

    /** ブックマーク名の候補用に、画面上の見出しっぽい文字列を拾う（読み取るのはUIの文字だけ） */
    const val PAGE_INFO_SCRIPT =
        "(function(){try{var h=document.querySelector('h1,h2,[class*=title i]');" +
            "return JSON.stringify({title:document.title||'',heading:h?(h.innerText||'').trim().slice(0,60):''});" +
            "}catch(e){return '{}'}})()"
}
