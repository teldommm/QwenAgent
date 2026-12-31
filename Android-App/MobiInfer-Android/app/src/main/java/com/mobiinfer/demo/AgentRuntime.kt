package com.mobiinfer.demo

import android.app.Application
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

internal class AgentRuntime(private val app: Application) {
    // PR_SET_PDEATHSIG follows the spawning thread. Keep it alive for all processes.
    private val launcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val base = app.noBackupFilesDir.resolve("linux").toPath()
    val workspace = Workspace(base)
    val journal by lazy {
        androidx.room.Room.databaseBuilder(app, TaskJournal::class.java, "operations.db").build().entries()
    }
    val boot get() = android.provider.Settings.Global.getInt(app.contentResolver, "boot_count", -1)
    suspend fun prepare() = withContext(launcher) {
        workspace.initialize()
        install()
        Unit
    }
    private val image get() = app.assets.open("linux-shell/image.bin")

    private suspend fun install(): File {
        val props = Properties()
        app.assets.open("linux-shell/image.properties").use { props.load(it) }
        val version = props.getProperty("version")
        require(version.matches(Regex("alpine-agent-[a-f0-9]{20}")))
        val root = base.resolve(version)
        for (dir in listOf("tmp","home"))
            Files.createDirectories(base.resolve(dir))
        if (!LinuxRootfs.complete(root)) {
            val required = props.getProperty("installedBytes").toLong() + 128L * 1024 * 1024
            val available = base.toFile().usableSpace
            check(available >= required) {
                val missing = (required - available + 1048575L) / 1048576L
                "Free at least $missing MiB to install the Linux environment."
            }
            val sha = MessageDigest.getInstance("SHA-256")
            image.use { stream ->
                val buf = ByteArray(256*1024)
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    sha.update(buf,0,n)
                }
            }
            check(sha.digest().joinToString("") { "%02x".format(it) } == props.getProperty("sha256")) {
                "The bundled Linux image is damaged"
            }
            app.assets.open("linux-shell/image.tsv").use { index ->
                image.use { LinuxRootfs.install(index, it, root) }
            }
            LinuxRootfs.cleanupObsoleteRoots(base,version)
        }
        check(Files.isRegularFile(root.resolve("usr/bin/node")))
        return root.toFile()
    }

    // The image has an empty resolv.conf. Use only DNS servers supplied by the
    // current network. Never downgrade Android Private DNS to cleartext DNS.
    private fun resolver(web: Boolean): String {
        if (!web) return ""
        val manager = app.getSystemService(android.net.ConnectivityManager::class.java) ?: return ""
        val network = manager.activeNetwork ?: return ""
        val links = manager.getLinkProperties(network) ?: return ""
        if (android.os.Build.VERSION.SDK_INT >= 28 && links.isPrivateDnsActive) return ""
        return links.dnsServers.mapNotNull { it.hostAddress }.take(3)
            .joinToString("") { "nameserver $it\n" }
    }

    suspend fun start(model: LlamaEngine.Session?, web: Boolean, cwd: String, tuning: Tuning = Tuning(),
                      info: ModelInfo? = null, history: Pair<String,Boolean>? = null): Process = withContext(launcher) {
        val root = install()
        val dns = base.resolve("resolv.conf")
        Files.write(dns, resolver(web).toByteArray(), java.nio.file.LinkOption.NOFOLLOW_LINKS,
            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)
        val libs = File(app.applicationInfo.nativeLibraryDir)
        val cmd = ProcessBuilder(
            libs.resolve("libmobilinux-start.so").path, android.os.Process.myPid().toString(),
            libs.resolve("libmobishell.so").path, "--kill-on-exit", "-0", "-r", root.path,
            "-b", base.resolve("work").toString()+":/workspace",
            "-b", dns.toString()+":/etc/resolv.conf",
            "-b", base.resolve("home").toString()+":/home/agent",
            "-b", "/dev/null", "-b", "/dev/zero", "-b", "/dev/urandom",
            "-w", if (history == null) cwd else "/",
            *(if (history != null) arrayOf("/usr/bin/node","--max-old-space-size=384","/opt/qwen-code/cli.js",
                  "--android-local-history",if (history.second) "delete" else "preview",cwd,history.first)
              else if (model == null) arrayOf("/bin/bash", "--noprofile", "--norc", "-i")
              else arrayOf("/usr/bin/node", "--max-old-space-size=768", "/opt/bridge.mjs",
                  "--acp", "--include-directories=/workspace", "--auth-type", "openai", "--model", model.modelName))
        ).directory(base.toFile())
        cmd.environment().apply {
            clear()
            put("PROOT_TMP_DIR",base.resolve("tmp").toString())
            put("PROOT_LOADER",libs.resolve("libmobilinux-loader.so").path)
            put("PATH","/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin")
            put("HOME","/home/agent")
            put("QWEN_RUNTIME_DIR","/home/agent/.qwen")
            put("GIT_TERMINAL_PROMPT","0")
            put("GIT_PAGER","cat")
            put("MPLBACKEND","Agg")
            put("OPENBLAS_NUM_THREADS","1")
            put("OMP_NUM_THREADS","1")
            put("PIP_DISABLE_PIP_VERSION_CHECK","1")
            put("PIP_FIND_LINKS","/opt/offline-packages")
            put("NPM_CONFIG_UPDATE_NOTIFIER","false")
            put("TMPDIR","/tmp")
            put("LANG","C.UTF-8")
            put("TERM","dumb")
            put("SHELL","/bin/bash")
            if (model == null) {
                put("PS1", "\\w $ ")
                put("HISTFILE", "/dev/null")
                return@apply
            }
            put("LOCAL_AGENT_TEMPERATURE", tuning.temperature.toString())
            put("LOCAL_AGENT_SAMPLING", tuning.sampling(checkNotNull(info)))
            if (tuning.limit > 0) put("QWEN_CODE_MAX_OUTPUT_TOKENS",
                minOf(tuning.limit, model.context - 1).toString())
            put("LOCAL_AGENT_COMPACT", tuning.compact.toString())
            put("OPENAI_BASE_URL",model.baseUrl)
            put("OPENAI_MODEL",model.modelName)
            put("LOCAL_AGENT_CONTEXT",model.context.toString())
            put("OPENAI_API_KEY","local-session")
            put("QWEN_CODE_DISABLE_PRECONNECT","1")
            put("QWEN_CODE_NO_RELAUNCH","1")
            put("LOCAL_AGENT_WEB", if (web) "1" else "0")
            put("NO_COLOR","1")
            put("DO_NOT_TRACK","1")
        }
        cmd.redirectErrorStream(model == null).start()
    }
}
