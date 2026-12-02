package com.damien.mesfichiers

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Mise à jour depuis les releases GitHub du dépôt. Le dépôt est privé : un jeton GitHub
 * en lecture seule (Contents : Read-only) est nécessaire, il est chiffré dans le Keystore.
 */
object Updater {
    private const val REPO = "damien2405/mes-fichiers"
    private const val ASSET = "MesFichiers.apk"
    private const val ACTION = "com.damien.mesfichiers.INSTALL_RESULT"

    class Release(val code: Long, val version: String, val assetUrl: String, val size: Long)

    var available by mutableStateOf<Release?>(null)
        private set
    var status by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set
    var progress by mutableFloatStateOf(0f)
        private set

    private lateinit var app: Context
    private lateinit var sp: SharedPreferences
    private var autoDone = false

    fun init(ctx: Context) {
        app = ctx.applicationContext
        sp = app.getSharedPreferences("updater", Context.MODE_PRIVATE)
        ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    var token: String
        get() = Vault.decrypt(sp.getString("token", "") ?: "")
        set(v) {
            sp.edit().putString("token", Vault.encrypt(v.trim())).apply()
        }

    val currentName: String
        get() = try {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }

    private val currentCode: Long
        get() = try {
            app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode
        } catch (e: Exception) {
            0L
        }

    /** Vérification silencieuse, une seule fois par lancement de l'appli. */
    suspend fun autoCheck() {
        if (autoDone || token.isBlank()) return
        autoDone = true
        check(manual = false)
    }

    suspend fun check(manual: Boolean) {
        if (busy) return
        busy = true
        if (manual) status = "Vérification…"
        try {
            val rel = withContext(Dispatchers.IO) { fetchLatest() }
            if (rel.code > currentCode) {
                available = rel
                status = "Version ${rel.version} disponible"
            } else {
                available = null
                if (manual) status = "✓ Tu as déjà la dernière version ($currentName)"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (manual) status = "✗ " + AppModel.friendly(e)
        } finally {
            busy = false
        }
    }

    private fun open(url: String, withAuth: Boolean, accept: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "MesFichiers")
        c.setRequestProperty("Accept", accept)
        val t = token
        if (withAuth && t.isNotBlank()) c.setRequestProperty("Authorization", "Bearer $t")
        return c
    }

    private fun fetchLatest(): Release {
        val c = open("https://api.github.com/repos/$REPO/releases/latest", true, "application/vnd.github+json")
        try {
            when (val code = c.responseCode) {
                200 -> {}
                401 -> throw IOException("Jeton GitHub invalide ou expiré")
                403, 404 -> throw IOException(
                    if (token.isBlank()) "Dépôt privé : renseigne un jeton GitHub" else "Le jeton n'a pas accès au dépôt (Contents : lecture)"
                )
                else -> throw IOException("GitHub a répondu $code")
            }
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = o.getString("tag_name")
            val code = tag.substringAfterLast('.').toLongOrNull() ?: throw IOException("Version illisible : $tag")
            val assets = o.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name") == ASSET) {
                    return Release(code, tag.removePrefix("v"), a.getString("url"), a.optLong("size", 0L))
                }
            }
            throw IOException("Pas de fichier $ASSET dans la release $tag")
        } finally {
            c.disconnect()
        }
    }

    private fun download(rel: Release): File {
        val dir = File(app.cacheDir, "update").apply { mkdirs() }
        val f = File(dir, ASSET)
        var url = rel.assetUrl
        var auth = true
        for (hop in 0 until 5) {
            val c = open(url, auth, "application/octet-stream")
            try {
                val code = c.responseCode
                if (code in 300..399) {
                    // le jeton ne doit pas suivre vers le stockage GitHub (il le refuserait)
                    url = c.getHeaderField("Location") ?: throw IOException("Redirection invalide")
                    auth = false
                    continue
                }
                if (code != 200) throw IOException("Téléchargement impossible (HTTP $code)")
                val total = if (c.contentLengthLong > 0) c.contentLengthLong else rel.size
                var done = 0L
                c.inputStream.use { ins ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) progress = (done.toFloat() / total).coerceIn(0f, 1f)
                        }
                    }
                }
                return f
            } finally {
                c.disconnect()
            }
        }
        throw IOException("Trop de redirections")
    }

    suspend fun downloadAndInstall() {
        val rel = available ?: return
        if (busy) return
        if (!app.packageManager.canRequestPackageInstalls()) {
            status = "Autorise « Installer des applis inconnues » pour Mes fichiers+, puis reviens ici"
            val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(i)
            return
        }
        busy = true
        progress = 0f
        status = "Téléchargement…"
        try {
            val f = withContext(Dispatchers.IO) { download(rel) }
            status = "Installation…"
            withContext(Dispatchers.IO) { install(f) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "✗ " + AppModel.friendly(e)
        } finally {
            busy = false
        }
    }

    private fun install(f: File) {
        val pi = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        if (Build.VERSION.SDK_INT >= 31) {
            // évite la confirmation quand Android l'autorise (mise à jour par l'installeur d'origine)
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            f.inputStream().use { ins ->
                s.openWrite("base.apk", 0, f.length()).use { out ->
                    ins.copyTo(out)
                    s.fsync(out)
                }
            }
            val intent = Intent(ACTION).setPackage(app.packageName)
            val pending = PendingIntent.getBroadcast(app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            s.commit(pending.intentSender)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirm != null) {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(confirm)
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> status = "✓ Mise à jour installée"
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Installation annulée"
                    status = "✗ $msg"
                }
            }
        }
    }
}
