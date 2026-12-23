package org.blindpilot.android.agent

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.blindpilot.android.core.Account
import org.blindpilot.android.core.Cancellation
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** The agent programs that can be installed on this device, all from npm. */
enum class AgentTool(val title: String, val command: String, val packageName: String, val account: String, val size: String) {
    OPENCODE("OpenCode", "opencode", "@opencode/cli-linux-arm64-musl", Account.LOCAL_AGENT, "about 150 MB and uses about 400 MB"),
    CLAUDE("Claude Code", "claude", "@anthropic-ai/claude-code-linux-arm64-musl", Account.CLAUDE_AGENT, "about 100 MB and uses about 350 MB"),
    CODEX("Codex", "codex", "@openai/codex", Account.CODEX_AGENT, "about 150 MB and uses about 450 MB"),
}

/**
 * Coding agents on this device: an Alpine Linux folder run through PRoot, which ships in the APK because
 * Android runs programs only from there. PRoot is a compatibility layer, not a security sandbox.
 */
class LocalAgent(private val context: Context) {
    private val directory = File(context.filesDir, "agent")
    private val root = File(directory, "root")
    /** Kept outside [root], so an update keeps sign-ins and sessions. */
    private val home = File(directory, "home")
    val workspace = File(directory, "workspace")
    private val log = File(directory, "server.log")
    private val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).followSslRedirects(false).build()
    private var process: Process? = null
    private var port = 0
    private val password = UUID.randomUUID().toString()

    /** The version is written last, so an interrupted setup is offered again. */
    val installed get() = installed(AgentTool.OPENCODE)
    fun installed(tool: AgentTool) = root.isDirectory && version(tool).isNotEmpty()
    val running get() = process?.isAlive == true
    fun version(tool: AgentTool = AgentTool.OPENCODE): String = versionFile(tool).takeIf { it.isFile }?.readText().orEmpty()
    private fun versionFile(tool: AgentTool) = File(directory, if (tool == AgentTool.OPENCODE) "version" else "${tool.command}.version")

    /** Installs [tool], or updates it and the Linux packages of an existing installation. */
    @Synchronized fun setUp(cancellation: Cancellation, tool: AgentTool = AgentTool.OPENCODE, status: (String) -> Unit, progress: (Long, Long) -> Unit): String {
        check(directory.mkdirs() || directory.isDirectory)
        require(directory.usableSpace > 1536L shl 20) { "The agent needs 1.5 GB of free space for setup." }
        listOf(home, workspace, File(directory, "tmp")).forEach { it.mkdirs() }
        val temporary = File(directory, "setup").apply { deleteTree(this); mkdirs() }
        try {
            if (!root.isDirectory) {
                status("Downloading Alpine Linux")
                val releases = text("$ALPINE/latest-releases.yaml", cancellation)
                val entry = releases.substringAfter("flavor: alpine-minirootfs", "").substringBefore("\n-")
                val name = Regex("file: (alpine-minirootfs-[\\w.\\-]+\\.tar\\.gz)").find(entry)?.groupValues?.get(1) ?: throw IOException("Alpine Linux published no usable release.")
                val sha = Regex("sha256: ([0-9a-f]{64})").find(entry)?.groupValues?.get(1) ?: throw IOException("Alpine Linux published no checksum.")
                val archive = File(temporary, "alpine.tar.gz")
                download("$ALPINE/$name", archive, "SHA-256", hex(sha), cancellation, progress)
                val fresh = File(temporary, "root").apply { mkdirs() }
                system(cancellation, "/system/bin/tar", "xzf", archive.path, "-C", fresh.path)
                // Android has no resolv.conf to pass on.
                File(fresh, "etc/resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
                // Renamed only when complete, so an interrupted setup never looks installed.
                if (!fresh.renameTo(root)) throw IOException("Cannot move the Linux environment into place.")
            }
            status("Downloading ${tool.title}")
            var latest = JSONObject(text("$NPM/${tool.packageName}/latest", cancellation))
            val version = latest.getString("version")
            if (version != version(tool) || !installed(tool)) {
                require(tool != AgentTool.OPENCODE || version.startsWith("2.")) { "OpenCode $version needs a newer BlindPilot." }
                // Codex publishes each platform as a version of the same package.
                if (tool == AgentTool.CODEX) latest = JSONObject(text("$NPM/${tool.packageName}/$version-linux-arm64", cancellation))
                val dist = latest.getJSONObject("dist")
                val archive = File(temporary, "tool.tgz")
                val sha = dist.getString("integrity").split(' ').first { it.startsWith("sha512-") }.removePrefix("sha512-")
                download(dist.getString("tarball"), archive, "SHA-512", Base64.getDecoder().decode(sha), cancellation, progress)
                system(cancellation, "/system/bin/tar", "xzf", archive.path, "-C", temporary.path)
                if (tool == AgentTool.OPENCODE) stop()
                val target = File(root, "usr/local/bin/${tool.command}").also { it.parentFile!!.mkdirs() }
                if (tool == AgentTool.CODEX) {
                    // Codex finds its helper programs beside its own folder.
                    val home = File(root, "opt/codex").also { it.parentFile!!.mkdirs(); deleteTree(it) }
                    if (!File(temporary, "package/vendor/aarch64-unknown-linux-musl").renameTo(home)) throw IOException("Cannot move Codex into place.")
                    Files.deleteIfExists(target.toPath())
                    Files.createSymbolicLink(target.toPath(), File("/opt/codex/bin/codex").toPath())
                } else {
                    val binary = File(temporary, if (tool == AgentTool.OPENCODE) "package/bin/opencode" else "package/claude")
                    if (!binary.setExecutable(true, true) || !binary.renameTo(target)) throw IOException("Cannot move ${tool.title} into place.")
                }
            }
            status("Installing Git and other tools")
            guest(cancellation, "apk add --no-progress -U -u git bash ripgrep curl ca-certificates libstdc++ libgcc openssh-client")
            guest(cancellation, "${tool.command} --version")
            versionFile(tool).writeText(version)
            return version
        } finally { deleteTree(temporary) }
    }

    /** Starts the server when needed and returns [account] pointed at it. */
    @Synchronized fun connect(account: Account, cancellation: Cancellation): Account {
        check(installed) { "The on-device agent is not set up. Open Menu, Coding agent, On this device, Set up." }
        if (!running) {
            port = ServerSocket(0).use { it.localPort }
            log.delete()
            process = ProcessBuilder(command("exec opencode serve --hostname 127.0.0.1 --port $port")).directory(directory).redirectErrorStream(true)
                .redirectOutput(log).also { environment(it); it.environment()["OPENCODE_SERVER_PASSWORD"] = password; it.environment()["OPENCODE_PASSWORD"] = password }.start()
        }
        val ready = account.copy(baseUrl = "http://127.0.0.1:$port", username = "opencode", apiKey = password, directory = account.directory.ifBlank { "/workspace" })
        val request = Request.Builder().url("${ready.baseUrl}/api/info").header("Authorization", okhttp3.Credentials.basic("opencode", password)).build()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (true) {
            cancellation.check()
            if (runCatching { client.newCall(request).execute().use { it.isSuccessful } }.getOrDefault(false)) return ready
            if (!running || System.nanoTime() > deadline) { stop(); throw IOException("The on-device agent did not start. " + log.takeIf { it.isFile }?.readText()?.takeLast(400).orEmpty()) }
            Thread.sleep(200)
        }
        @Suppress("UNREACHABLE_CODE") account
    }

    @Synchronized fun stop() {
        val current = process ?: return
        process = null
        current.destroy()
        if (!current.waitFor(3, TimeUnit.SECONDS)) current.destroyForcibly()
    }

    /** Runs an installed tool in [folder]. Its messages arrive on standard output; its log goes to a file. */
    fun start(tool: AgentTool, folder: String, arguments: List<String>, variables: Map<String, String> = emptyMap()): Process {
        check(installed(tool)) { "${tool.title} is not set up. Open Menu, Coding agent, On this device." }
        val place = folder.ifBlank { "/workspace" }
        require(!place.startsWith("/workspace") || File(workspace, place.removePrefix("/workspace").trimStart('/')).isDirectory) { "The project folder $place no longer exists. Choose another in Menu, Coding agent, Project folder." }
        return ProcessBuilder(command("exec \"\$0\" \"\$@\"", place) + tool.command + arguments).directory(directory)
            .redirectError(errors(tool)).also { environment(it); it.environment().putAll(variables) }.start()
    }
    fun errors(tool: AgentTool) = File(directory, "${tool.command}.log")

    /** Removes the program; its sign-in stays unless [LocalAgent.remove] deletes everything. */
    @Synchronized fun remove(tool: AgentTool) {
        versionFile(tool).delete()
        Files.deleteIfExists(File(root, "usr/local/bin/${tool.command}").toPath())
        if (tool == AgentTool.CODEX) deleteTree(File(root, "opt/codex"))
    }

    @Synchronized fun remove() {
        stop()
        deleteTree(directory)
    }

    fun projects(): List<String> = workspace.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.map { it.name }.sortedWith(String.CASE_INSENSITIVE_ORDER)
    fun newProject(name: String): File = File(workspace, projectName(name)).also { require(!it.exists()) { "A project named ${it.name} already exists." }; check(it.mkdirs()) { "Cannot create the project folder." } }

    fun deleteProject(name: String) = deleteTree(File(workspace, projectName(name)))
    /** Symbolic links in the Linux folder point outside it; delete the links, not their targets. */
    private fun deleteTree(folder: File) { if (folder.exists()) Files.walk(folder.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) } }

    fun exportProject(name: String, output: OutputStream, cancellation: Cancellation): Int = zip(File(workspace, projectName(name)), output, cancellation)
    fun importProject(name: String, input: InputStream, cancellation: Cancellation): Int {
        val target = newProject(name)
        try { return unzip(input, target, cancellation) } catch (e: Exception) { deleteTree(target); throw e }
    }

    private fun command(script: String, folder: String = "/workspace"): List<String> {
        val libraries = context.applicationInfo.nativeLibraryDir
        return listOf("$libraries/libproot.so", "--kill-on-exit", "--link2symlink", "-0", "-r", root.path, "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${home.path}:/root", "-b", "${workspace.path}:/workspace", "-w", folder, "/bin/sh", "-c", script)
    }
    private fun environment(builder: ProcessBuilder) = builder.environment().apply {
        val libraries = context.applicationInfo.nativeLibraryDir
        clear()
        put("LD_LIBRARY_PATH", libraries); put("PROOT_LOADER", "$libraries/libproot-loader.so"); put("PROOT_TMP_DIR", File(directory, "tmp").path)
        put("HOME", "/root"); put("USER", "root"); put("SHELL", "/bin/bash"); put("TMPDIR", "/tmp"); put("LANG", "C.UTF-8")
        put("PATH", "/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin")
        // Setup updates it, so the running copy must not replace itself.
        put("OPENCODE_DISABLE_AUTOUPDATE", "true"); put("OPENCODE_FLAGS", "todo")
        put("DISABLE_AUTOUPDATER", "1"); put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1")
        // A project's own configuration can start programs without asking, and projects can come from anywhere.
        put("OPENCODE_DISABLE_PROJECT_CONFIG", "true")
    }
    private fun guest(cancellation: Cancellation, script: String) = run(ProcessBuilder(command(script)).also(::environment), cancellation)
    private fun system(cancellation: Cancellation, vararg command: String) = run(ProcessBuilder(*command), cancellation)
    private fun run(builder: ProcessBuilder, cancellation: Cancellation): String {
        val child = builder.directory(directory).redirectErrorStream(true).start()
        cancellation.onCancel { child.destroyForcibly() }
        val output = child.inputStream.bufferedReader().readText()
        val code = child.waitFor()
        cancellation.check()
        if (code != 0) throw IOException("Setup failed (exit code $code). ${output.trim().takeLast(400)}")
        return output
    }

    private fun text(url: String, cancellation: Cancellation): String = open(url, cancellation).use { it.body!!.string() }
    private fun open(url: String, cancellation: Cancellation): okhttp3.Response {
        require(url.startsWith("https://")) { "Setup downloads need HTTPS." }
        cancellation.check()
        val call = client.newCall(Request.Builder().url(url).header("Accept-Encoding", "identity").build())
        cancellation.onCancel(call::cancel)
        val response = call.execute()
        if (!response.isSuccessful) { response.close(); throw IOException("Download failed with HTTP ${response.code}.") }
        return response
    }
    private fun download(url: String, file: File, algorithm: String, expected: ByteArray, cancellation: Cancellation, progress: (Long, Long) -> Unit) {
        val digest = MessageDigest.getInstance(algorithm)
        open(url, cancellation).use { response ->
            val total = response.body!!.contentLength()
            var done = 0L
            response.body!!.byteStream().use { input -> file.outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (true) {
                    cancellation.check()
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n); digest.update(buffer, 0, n); done += n
                    progress(done, total)
                }
            } }
        }
        if (!digest.digest().contentEquals(expected)) throw IOException("The download does not match its published checksum. Nothing was installed.")
    }
    private fun hex(value: String) = ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    companion object {
        private const val ALPINE = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64"
        private const val NPM = "https://registry.npmjs.org"

        fun projectName(value: String): String = value.trim().also {
            require(it.isNotEmpty() && !it.startsWith(".") && it.none { c -> c in "/\\:*?\"<>|" || c.isISOControl() }) { "Enter a project name without slashes, colons, quotes, or a leading dot." }
        }

        /** Symbolic links are left out: they can point outside the project. Returns the number of files. */
        internal fun zip(source: File, output: OutputStream, cancellation: Cancellation): Int {
            var count = 0
            ZipOutputStream(output).use { zip ->
                source.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.filter { it != source && !Files.isSymbolicLink(it.toPath()) }.forEach { file ->
                    cancellation.check()
                    val name = file.relativeTo(source).invariantSeparatorsPath
                    zip.putNextEntry(ZipEntry(if (file.isDirectory) "$name/" else name))
                    if (file.isFile) { file.inputStream().use { it.copyTo(zip) }; count++ }
                    zip.closeEntry()
                }
            }
            return count
        }

        internal fun unzip(input: InputStream, target: File, cancellation: Cancellation): Int {
            val base = target.canonicalFile
            var count = 0
            ZipInputStream(input).use { zip ->
                while (true) {
                    cancellation.check()
                    val entry = zip.nextEntry ?: break
                    // Archives made on Windows can use backslashes.
                    val file = File(base, entry.name.replace('\\', '/')).canonicalFile
                    require(file.path == base.path || file.path.startsWith(base.path + File.separator)) { "The archive has a file outside its own folder. Nothing was imported." }
                    if (entry.name.endsWith("/") || entry.name.endsWith("\\")) { file.mkdirs(); continue }
                    file.parentFile!!.mkdirs()
                    file.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            cancellation.check()
                            val n = zip.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            // An archive bomb must not fill the device.
                            if (base.usableSpace < 200L shl 20) throw IOException("Not enough free space to import this archive.")
                        }
                    }
                    count++
                }
            }
            require(count > 0) { "This is not a ZIP archive, or it is empty." }
            return count
        }
    }
}
