package dev.droiddev.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.os.Environment
import android.os.Process
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The Ubuntu userland under proot: where it lives and how a command runs in it. */
object LinuxRuntime {
    private const val DIR = "linuxfs"
    private const val READY = ".droiddev-ready"

    fun rootDir(context: Context) = File(context.filesDir, DIR)

    fun isInstalled(context: Context) = File(rootDir(context), READY).isFile

    fun hasRootfs(context: Context) = isInstalled(context)

    internal fun markReady(context: Context) = File(rootDir(context), READY).writeText("")

    /** Android 10+ executes files only from the APK's extracted libraries for targetSdk 29+, so proot ships there. */
    private fun prootBinary(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    fun prootLoader(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libproot-loader.so")

    fun prootTempDir(context: Context) = File(context.noBackupFilesDir, "proot").apply { mkdirs() }

    /** The phone's shared storage, when the app may use it. */
    fun sharedStorage(): File? = Environment.getExternalStorageDirectory().takeIf { Environment.isExternalStorageManager() && it.canRead() }

    /** proot's command line for [guestCommand], run as the userland's root so apt works; on the phone it is still the app's uid. */
    fun command(context: Context, guestCommand: List<String>, cwd: String = "/root"): List<String> {
        val root = rootDir(context)
        prepare(context)
        val cmd = mutableListOf(prootBinary(context).path, "--kill-on-exit", "--link2symlink", "-0", "-r", root.path, "-w", cwd)
        for (spec in binds(context)) cmd += listOf("-b", spec)
        cmd += guestCommand
        return cmd
    }

    fun environment(context: Context, env: MutableMap<String, String>) {
        env.remove("LD_PRELOAD")
        env.remove("LD_AUDIT")
        env.remove("LD_LIBRARY_PATH")
        env["PROOT_LOADER"] = prootLoader(context).path
        env["PROOT_TMP_DIR"] = prootTempDir(context).path
    }

    private fun binds(context: Context): List<String> {
        val root = rootDir(context)
        val binds = mutableListOf(
            "/dev", "/proc", "/sys",
            "/dev/urandom:/dev/random",
            "/proc/self/fd:/dev/fd",
            "/proc/self/fd/0:/dev/stdin",
            "/proc/self/fd/1:/dev/stdout",
            "/proc/self/fd/2:/dev/stderr",
            context.filesDir.path,
            context.cacheDir.path,
        )
        val shm = File(context.noBackupFilesDir, "shm").apply { mkdirs() }
        binds += "${shm.path}:/dev/shm"
        val empty = File(root, "etc/droiddev/empty").apply { mkdirs() }
        binds += "${empty.path}:/sys/fs/selinux"
        sharedStorage()?.let { binds += it.path; binds += "${it.path}:/sdcard" }
        // Android hides these from apps; programs that read them (Node's os.cpus, Gradle's memory checks) then fail.
        val fake = File(root, "etc/droiddev/proc")
        for ((name, path) in PROC_STANDINS) {
            val standIn = File(fake, name)
            if (standIn.isFile && !File(path).canRead()) binds += "${standIn.path}:$path"
        }
        return binds
    }

    private val PROC_STANDINS = listOf(
        "stat" to "/proc/stat", "version" to "/proc/version", "loadavg" to "/proc/loadavg",
        "uptime" to "/proc/uptime", "vmstat" to "/proc/vmstat",
    )

    /** Accounts, DNS and stand-ins, refreshed before every start because the network and uid can change. */
    @Synchronized
    fun prepare(context: Context) {
        val root = rootDir(context)
        if (!File(root, "etc").isDirectory) return
        val uid = Process.myUid()
        runCatching {
            writeIfChanged(File(root, "etc/passwd"), mergedAccounts(read(File(root, "etc/passwd")),
                "root:x:$uid:$uid:root:/root:/bin/bash", "root:x:0:0:root:/root:/bin/bash", uid))
            writeIfChanged(File(root, "etc/group"), mergedAccounts(read(File(root, "etc/group")), "root:x:$uid:", "root:x:0:", uid))
        }
        runCatching { writeIfChanged(File(root, "etc/resolv.conf"), resolvConf(context)) }
        runCatching {
            if (!File(root, "etc/hosts").isFile || !read(File(root, "etc/hosts")).orEmpty().contains("localhost"))
                File(root, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
        }
        runCatching { writeProcStandIns(File(root, "etc/droiddev/proc")) }
    }

    private fun resolvConf(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val servers = runCatching { cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty().mapNotNull { it.hostAddress } }
            .getOrDefault(emptyList())
        // A link-local server with a scope id is not usable from glibc's resolver.
        val usable = servers.filter { !it.contains('%') }.take(2)
        return (usable + listOf("1.1.1.1", "8.8.8.8")).distinct().joinToString("") { "nameserver $it\n" }
    }

    private fun writeProcStandIns(dir: File) {
        dir.mkdirs()
        val cpus = Runtime.getRuntime().availableProcessors()
        val stat = buildString {
            append("cpu  1000 0 1000 100000 0 0 0 0 0 0\n")
            for (i in 0 until cpus) append("cpu$i 100 0 100 10000 0 0 0 0 0 0\n")
            append("intr 0\nctxt 0\nbtime ${System.currentTimeMillis() / 1000 - android.os.SystemClock.elapsedRealtime() / 1000}\nprocesses 0\nprocs_running 1\nprocs_blocked 0\n")
        }
        val uptime = android.os.SystemClock.elapsedRealtime() / 1000.0
        val files = mapOf(
            "stat" to stat,
            "version" to "Linux version ${System.getProperty("os.version")} (droiddev) #1 SMP PREEMPT\n",
            "loadavg" to "0.50 0.50 0.50 1/100 1000\n",
            "uptime" to "%.2f %.2f\n".format(java.util.Locale.ROOT, uptime, uptime),
            "vmstat" to "nr_free_pages 100000\n",
        )
        for ((name, text) in files) {
            val f = File(dir, name)
            if (name == "uptime" || !f.isFile) f.writeText(text)
        }
    }

    internal fun mergedAccounts(existing: String?, own: String, zero: String, uid: Int): String {
        val out = StringBuilder(own).append('\n').append(zero).append('\n')
        existing?.lineSequence()?.forEach { line ->
            if (line.isBlank()) return@forEach
            val fields = line.split(':')
            if (fields.size <= 2) return@forEach
            if (fields[0] == "root" || fields[2] == "0" || fields[2] == uid.toString()) return@forEach
            out.append(line).append('\n')
        }
        return out.toString()
    }

    private fun read(file: File) = runCatching { file.readText() }.getOrNull()

    private fun writeIfChanged(file: File, text: String) {
        if (read(file) == text) return
        val staged = File.createTempFile(file.name, ".staged", file.parentFile)
        staged.writeText(text)
        Files.move(staged.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}
