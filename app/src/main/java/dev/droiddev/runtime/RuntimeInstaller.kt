package dev.droiddev.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.system.Os
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.droiddev.agent.AgentHostService
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Downloads Ubuntu's base system and unpacks it as the userland. */
object RuntimeInstaller {
    private const val URL_BASE = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"
    private const val SHA256 = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"

    sealed interface State {
        data object Idle : State
        data class Working(val step: String, val progress: Float?) : State
        data class Failed(val error: String) : State
    }

    var state by mutableStateOf<State>(State.Idle)
        private set

    val busy get() = state is State.Working

    private val main = Handler(Looper.getMainLooper())

    fun install(context: Context, onDone: () -> Unit) {
        if (busy) return
        val app = context.applicationContext
        state = State.Working("Downloading Ubuntu", 0f)
        AgentHostService.setupStarted(app)
        Thread({
            val result = runCatching { installBlocking(app) }
            main.post {
                AgentHostService.setupEnded(app)
                state = result.exceptionOrNull()?.let { State.Failed(it.message ?: it.javaClass.simpleName) } ?: State.Idle
                if (result.isSuccess) onDone()
            }
        }, "runtime-install").start()
    }

    private fun report(step: String, progress: Float?) = main.post { state = State.Working(step, progress) }

    private fun installBlocking(app: Context) {
        val archive = File(app.cacheDir, "ubuntu-base.tar.gz")
        if (!archive.isFile || sha256(archive) != SHA256) download(archive)
        check(sha256(archive) == SHA256) { "The download did not match Ubuntu's checksum. Try again." }
        val root = LinuxRuntime.rootDir(app)
        val staging = File(app.filesDir, "linuxfs.partial")
        deleteTree(staging)
        staging.mkdirs()
        extract(archive, staging, archive.length())
        deleteTree(root)
        check(staging.renameTo(root)) { "Could not move the userland into place" }
        archive.delete()
        File(root, "etc/apt/apt.conf.d/99droiddev").writeText(
            // apt drops to the _apt user for downloads, which proot's fake root cannot switch to.
            "APT::Sandbox::User \"root\";\nAcquire::Languages \"none\";\n")
        File(root, "root/.local/bin").mkdirs()
        File(root, "tmp").apply { mkdirs(); setWritable(true, false) }
        LinuxRuntime.prepare(app)
        LinuxRuntime.markReady(app)
    }

    private fun download(target: File) {
        val connection = URL(URL_BASE).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 60_000
        try {
            check(connection.responseCode == 200) { "Ubuntu's server answered ${connection.responseCode}" }
            val total = connection.contentLengthLong
            var done = 0L
            var shown = -1
            target.outputStream().use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != shown) {
                            shown = pct
                            report("Downloading Ubuntu", if (total > 0) done.toFloat() / total else null)
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun extract(archive: File, into: File, size: Long) {
        val links = mutableListOf<Pair<File, File>>()
        val counting = CountingStream(archive.inputStream().buffered())
        TarArchiveInputStream(GzipCompressorInputStream(counting)).use { tar ->
            var lastShown = -1
            while (true) {
                val entry = tar.nextEntry ?: break
                val name = entry.name.removePrefix("./").trimEnd('/')
                if (name.isEmpty() || name.split('/').any { it == ".." }) continue
                val file = File(into, name)
                when {
                    entry.isDirectory -> file.mkdirs()
                    entry.isSymbolicLink -> {
                        file.parentFile?.mkdirs()
                        file.delete()
                        Os.symlink(entry.linkName, file.path)
                    }
                    entry.isLink -> links += file to File(into, entry.linkName.removePrefix("./"))
                    entry.isFile -> {
                        file.parentFile?.mkdirs()
                        file.outputStream().use { tar.copyTo(it) }
                        Os.chmod(file.path, entry.mode and 0x1ff or 0x180)
                    }
                }
                val pct = (counting.count * 100 / size.coerceAtLeast(1)).toInt()
                if (pct != lastShown) {
                    lastShown = pct
                    report("Unpacking Ubuntu", counting.count.toFloat() / size)
                }
            }
        }
        // Hard links become copies: the app's storage may refuse link(2).
        for ((link, target) in links) runCatching {
            link.parentFile?.mkdirs()
            target.copyTo(link, overwrite = true)
            Os.chmod(link.path, Os.stat(target.path).st_mode and 0xfff)
        }
    }

    private class CountingStream(private val input: java.io.InputStream) : java.io.FilterInputStream(input) {
        var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun remove(context: Context) {
        deleteTree(LinuxRuntime.rootDir(context.applicationContext))
    }
}

/** Deletes [dir] without following symlinks: the userland's absolute links point at host paths. */
fun deleteTree(dir: File) {
    val path = dir.toPath()
    if (!java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
    java.nio.file.Files.walkFileTree(path, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
        override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
            runCatching { java.nio.file.Files.delete(file) }
            return java.nio.file.FileVisitResult.CONTINUE
        }
        override fun visitFileFailed(file: java.nio.file.Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
            runCatching { java.nio.file.Files.delete(file) }
            return java.nio.file.FileVisitResult.CONTINUE
        }
        override fun postVisitDirectory(d: java.nio.file.Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
            runCatching { d.toFile().setWritable(true); java.nio.file.Files.delete(d) }
            return java.nio.file.FileVisitResult.CONTINUE
        }
        override fun preVisitDirectory(d: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
            d.toFile().setWritable(true)
            return java.nio.file.FileVisitResult.CONTINUE
        }
    })
}
