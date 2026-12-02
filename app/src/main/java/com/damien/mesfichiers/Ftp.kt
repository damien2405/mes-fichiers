package com.damien.mesfichiers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.util.TrustManagerUtils
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException

enum class Security(val label: String) {
    NONE("Aucune"),
    FTPS_EXPLICIT("FTPS (explicite)"),
    FTPS_IMPLICIT("FTPS (implicite)")
}

enum class Protocol(val label: String, val defaultPort: Int) {
    FTP("FTP / FTPS", 21),
    SFTP("SFTP (SSH)", 22)
}

data class FtpConfig(
    val protocol: Protocol = Protocol.FTP,
    val host: String,
    val port: Int = 21,
    val security: Security = Security.NONE,
    val user: String = "",
    val password: String = "",
    val anonymous: Boolean = false,
    val passive: Boolean = true,
    val encoding: String = "UTF-8",
    val trustAll: Boolean = false,
    val startPath: String = ""
)

data class FtpEntry(
    val name: String,
    val isDir: Boolean,
    val isLink: Boolean,
    val size: Long,
    val modified: Long
)

/** Dossier ouvert en priorité sur un serveur sans dossier de départ défini. */
const val DEFAULT_START = "/DATA/Documents/Serveur_Maison"

/** Connexion ouverte vers un serveur distant, quel que soit le protocole (FTP/FTPS ou SFTP). */
interface Remote {
    fun list(path: String): List<FtpEntry>
    fun download(path: String, out: OutputStream)
    fun rename(from: String, to: String)
    fun deleteRecursive(path: String, isDir: Boolean, isLink: Boolean)

    /** "~" désigne le dossier de départ ; tout autre chemin est renvoyé tel quel. */
    fun resolve(path: String, start: String): String
    fun isAlive(): Boolean
    fun close()
}

object FtpOps {

    /** Ouvre une connexion authentifiée. Bloquant : à appeler hors du thread principal. */
    fun open(cfg: FtpConfig): Remote =
        if (cfg.protocol == Protocol.SFTP) openSftp(cfg) else FtpRemote(openFtp(cfg))

    fun quietClose(c: Remote?) {
        try { c?.close() } catch (e: Exception) { /* ignoré */ }
    }

    fun list(c: Remote, path: String): List<FtpEntry> = c.list(path)
    fun download(c: Remote, path: String, out: OutputStream) = c.download(path, out)
    fun rename(c: Remote, from: String, to: String) = c.rename(from, to)
    fun deleteRecursive(c: Remote, path: String, isDir: Boolean, isLink: Boolean) =
        c.deleteRecursive(path, isDir, isLink)
    fun resolve(c: Remote, path: String, start: String = ""): String = c.resolve(path, start)

    fun join(dir: String, name: String): String = if (dir.endsWith("/")) dir + name else "$dir/$name"

    fun parentOf(path: String): String {
        val i = path.trimEnd('/').lastIndexOf('/')
        return if (i <= 0) "/" else path.substring(0, i)
    }

    // ------------------------------------------------------------------ FTP / FTPS

    private fun openFtp(cfg: FtpConfig): FTPClient {
        val client: FTPClient = when (cfg.security) {
            Security.NONE -> FTPClient()
            Security.FTPS_EXPLICIT -> FTPSClient(false)
            Security.FTPS_IMPLICIT -> FTPSClient(true)
        }
        if (client is FTPSClient && cfg.trustAll) {
            client.setTrustManager(TrustManagerUtils.getAcceptAllTrustManager())
        }
        client.setConnectTimeout(15_000)
        client.setDefaultTimeout(30_000)
        client.setControlEncoding(cfg.encoding)
        client.setAutodetectUTF8(true)
        try {
            client.connect(cfg.host.trim(), cfg.port)
            if (!FTPReply.isPositiveCompletion(client.replyCode)) {
                throw IOException("Le serveur a refusé la connexion")
            }
            val ok = if (cfg.anonymous) client.login("anonymous", "anonymous@") else client.login(cfg.user, cfg.password)
            if (!ok) throw IOException("Identifiants refusés par le serveur")
            if (client is FTPSClient) {
                client.execPBSZ(0)
                client.execPROT("P")
            }
            if (cfg.passive) client.enterLocalPassiveMode() else client.enterLocalActiveMode()
            client.setFileType(FTP.BINARY_FILE_TYPE)
            client.setBufferSize(128 * 1024)
            client.setDataTimeout(30_000)
        } catch (t: Throwable) {
            FtpRemote(client).close()
            throw t
        }
        return client
    }

    // ------------------------------------------------------------------ SFTP

    private fun openSftp(cfg: FtpConfig): Remote {
        val user = cfg.user.trim()
        if (user.isEmpty()) throw IOException("Renseigne le nom d'utilisateur SSH")
        var session: Session? = null
        try {
            val jsch = JSch()
            val s = jsch.getSession(user, cfg.host.trim(), cfg.port)
            session = s
            s.setPassword(cfg.password)
            // usage personnel : on ne vérifie pas l'empreinte du serveur
            s.setConfig("StrictHostKeyChecking", "no")
            s.setConfig("PreferredAuthentications", "password,keyboard-interactive")
            s.setServerAliveInterval(20_000)
            s.setTimeout(30_000)
            s.connect(15_000)
            val ch = s.openChannel("sftp") as ChannelSftp
            ch.connect(15_000)
            try {
                ch.setFilenameEncoding(cfg.encoding)
            } catch (e: SftpException) {
                // codage non géré : on garde celui par défaut
            }
            return SftpRemote(s, ch)
        } catch (e: JSchException) {
            try { session?.disconnect() } catch (x: Exception) { /* ignoré */ }
            throw translate(e)
        } catch (t: Throwable) {
            try { session?.disconnect() } catch (x: Exception) { /* ignoré */ }
            throw t
        }
    }

    /** Transforme les erreurs JSch en erreurs lisibles, ou en exceptions réseau déjà gérées par l'appli. */
    fun translate(e: JSchException): IOException {
        val cause = e.cause
        val msg = e.message ?: ""
        return when {
            cause is IOException && cause !is SocketTimeoutException && cause.javaClass.name != "java.io.IOException" -> cause
            cause is SocketTimeoutException || msg.contains("timeout", ignoreCase = true) ->
                SocketTimeoutException("Délai dépassé : le serveur ne répond pas")
            msg.contains("Auth fail", ignoreCase = true) || msg.contains("Auth cancel", ignoreCase = true) ->
                IOException("Identifiants refusés par le serveur")
            msg.contains("algorithm negotiation fail", ignoreCase = true) ->
                IOException("Aucun algorithme SSH commun avec le serveur : $msg")
            msg.contains("Connection refused", ignoreCase = true) ->
                java.net.ConnectException("Connexion refusée")
            msg.contains("UnknownHost", ignoreCase = true) ->
                java.net.UnknownHostException(msg.substringAfter("UnknownHostException:").trim())
            else -> IOException(if (msg.isBlank()) "Erreur SSH" else "Erreur SSH : $msg")
        }
    }
}

/** FTP / FTPS via Apache commons-net. */
class FtpRemote(private val c: FTPClient) : Remote {

    override fun list(path: String): List<FtpEntry> {
        var files: Array<FTPFile>? = null
        // MLSD donne des dates fiables ; si le serveur ne le gère pas, on retombe sur LIST
        val m: Array<FTPFile>? = c.mlistDir(path)
        if (m != null && FTPReply.isPositiveCompletion(c.replyCode)) files = m
        if (files == null) {
            files = c.listFiles(path)
            if (!FTPReply.isPositiveCompletion(c.replyCode)) {
                throw IOException("Dossier inaccessible : " + c.replyString.trim())
            }
        }
        val out = ArrayList<FtpEntry>()
        for (f in files!!) {
            if (f == null) continue
            val raw = f.name ?: continue
            if (raw.isEmpty() || raw == "." || raw == ".." || raw.startsWith("/")) continue
            val name = raw.substringAfterLast('/')
            if (name.isEmpty() || name == "." || name == "..") continue
            val link = f.isSymbolicLink
            // un lien sans extension est traité comme un dossier (cas fréquent des partages NAS)
            val dir = f.isDirectory || (link && !name.contains('.'))
            val ts = f.timestamp
            out.add(FtpEntry(name, dir, link, if (f.size > 0) f.size else 0L, ts?.timeInMillis ?: 0L))
        }
        return out
    }

    override fun download(path: String, out: OutputStream) {
        if (!c.retrieveFile(path, out)) {
            throw IOException("Téléchargement impossible : " + c.replyString.trim())
        }
    }

    override fun rename(from: String, to: String) {
        if (!c.rename(from, to)) throw IOException("Renommage impossible : " + c.replyString.trim())
    }

    override fun deleteRecursive(path: String, isDir: Boolean, isLink: Boolean) {
        if (isLink || !isDir) {
            if (!c.deleteFile(path)) throw IOException("Suppression impossible : " + c.replyString.trim())
            return
        }
        for (e in list(path)) {
            deleteRecursive(FtpOps.join(path, e.name), e.isDir, e.isLink)
        }
        if (!c.removeDirectory(path)) throw IOException("Suppression impossible : " + c.replyString.trim())
    }

    override fun resolve(path: String, start: String): String {
        if (path != "~") return path
        // dossier de départ choisi (ou celui par défaut) s'il existe, sinon dossier de connexion
        val wanted = start.ifBlank { DEFAULT_START }
        if (c.changeWorkingDirectory(wanted)) return wanted
        return c.printWorkingDirectory() ?: "/"
    }

    override fun isAlive(): Boolean = try {
        c.sendNoOp()
    } catch (e: Exception) {
        false
    }

    override fun close() {
        try {
            if (c.isConnected) {
                try { c.logout() } catch (e: Exception) { /* ignoré */ }
                c.disconnect()
            }
        } catch (e: Exception) { /* ignoré */ }
    }
}

/** SFTP (SSH) via JSch. */
class SftpRemote(private val session: Session, private val ch: ChannelSftp) : Remote {

    private inline fun <T> sftp(what: String, block: () -> T): T = try {
        block()
    } catch (e: SftpException) {
        throw IOException(what + " : " + (e.message ?: "erreur SFTP"))
    }

    override fun list(path: String): List<FtpEntry> {
        val entries = sftp("Dossier inaccessible") { ch.ls(path) }
        val out = ArrayList<FtpEntry>()
        for (o in entries) {
            val e = o as ChannelSftp.LsEntry
            val name = e.getFilename()
            if (name.isEmpty() || name == "." || name == "..") continue
            val a = e.getAttrs()
            var dir = a.isDir()
            val link = a.isLink()
            var size = a.getSize()
            var mtime = a.getMTime() * 1000L
            if (link) {
                // on suit le lien pour savoir si la cible est un dossier
                try {
                    val t = ch.stat(FtpOps.join(path, name))
                    dir = t.isDir()
                    size = t.getSize()
                    mtime = t.getMTime() * 1000L
                } catch (x: SftpException) {
                    dir = false
                }
            }
            out.add(FtpEntry(name, dir, link, if (size > 0) size else 0L, mtime))
        }
        return out
    }

    override fun download(path: String, out: OutputStream) {
        sftp("Téléchargement impossible") { ch.get(path, out) }
    }

    override fun rename(from: String, to: String) {
        sftp("Renommage impossible") { ch.rename(from, to) }
    }

    override fun deleteRecursive(path: String, isDir: Boolean, isLink: Boolean) {
        if (isLink || !isDir) {
            sftp("Suppression impossible") { ch.rm(path) }
            return
        }
        for (e in list(path)) {
            deleteRecursive(FtpOps.join(path, e.name), e.isDir, e.isLink)
        }
        sftp("Suppression impossible") { ch.rmdir(path) }
    }

    override fun resolve(path: String, start: String): String {
        if (path != "~") return path
        val wanted = start.ifBlank { DEFAULT_START }
        try {
            if (ch.stat(wanted).isDir()) return wanted
        } catch (e: SftpException) {
            // introuvable : on retombe sur le dossier personnel
        }
        return try { ch.pwd() } catch (e: SftpException) { "/" }
    }

    override fun isAlive(): Boolean = session.isConnected && ch.isConnected && !ch.isClosed

    override fun close() {
        try { ch.disconnect() } catch (e: Exception) { /* ignoré */ }
        try { session.disconnect() } catch (e: Exception) { /* ignoré */ }
    }
}

/**
 * Petit pool de connexions : une connexion n'est pas thread-safe, et charger
 * des miniatures demande plusieurs transferts en parallèle.
 */
class FtpPool(private val cfg: FtpConfig, size: Int = 3) {
    private val sem = Semaphore(size)
    private val idle = ArrayDeque<Remote>()
    @Volatile private var closed = false

    suspend fun <T> use(block: (Remote) -> T): T = sem.withPermit {
        withContext(Dispatchers.IO) {
            var reused: Remote? = synchronized(idle) { idle.removeLastOrNull() }
            if (reused != null && !reused.isAlive()) {
                FtpOps.quietClose(reused)
                reused = null
            }
            val client = reused ?: FtpOps.open(cfg)
            try {
                val result = block(client)
                if (closed) FtpOps.quietClose(client) else synchronized(idle) { idle.addLast(client) }
                result
            } catch (t: Throwable) {
                FtpOps.quietClose(client)
                throw t
            }
        }
    }

    fun close() {
        closed = true
        synchronized(idle) {
            for (c in idle) FtpOps.quietClose(c)
            idle.clear()
        }
    }
}
