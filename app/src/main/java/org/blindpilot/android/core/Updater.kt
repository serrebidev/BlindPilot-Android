package org.blindpilot.android.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** A newer published release: its version, notes, and the APK with its checksum file. */
data class Release(val version: String, val notes: String, val apkUrl: String, val sha256Url: String)

/**
 * Checks Forgejo for a newer release, downloads the APK, checks it against the published
 * SHA-256, and hands it to Android's package installer, which asks the user to confirm.
 * Every release is signed with the same key, so the update keeps saved accounts.
 */
class Updater(
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).followSslRedirects(false).build(),
    private val api: String = "https://git.serrebiradio.com/api/v1/repos/serrebi/BlindPilot-Android/releases/latest",
) {
    /** The latest release when it is newer than [current], else null. */
    fun check(current: String, cancellation: Cancellation): Release? {
        val call = client.newCall(Request.Builder().url(api).header("Accept", "application/json").build())
        cancellation.onCancel(call::cancel)
        val release = call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("The update server answered HTTP ${response.code}.")
            JSONObject(response.body?.string() ?: throw IOException("The update server sent nothing."))
        }
        val version = release.optString("tag_name").removePrefix("v")
        if (!isNewer(version, current)) return null
        val assets = release.optJSONArray("assets") ?: throw IOException("Release $version has no files.")
        val urls = (0 until assets.length()).mapNotNull(assets::optJSONObject).associate { it.optString("name") to it.optString("browser_download_url") }
        val apk = urls.keys.firstOrNull { it.endsWith(".apk") } ?: throw IOException("Release $version has no APK.")
        val sha = urls["$apk.sha256"] ?: throw IOException("Release $version has no checksum, so it cannot be verified.")
        return Release(version, release.optString("body"), urls.getValue(apk), sha)
    }

    /** Downloads into [dir] and returns the APK only when it matches the published SHA-256. */
    fun download(release: Release, dir: File, cancellation: Cancellation, progress: (Long, Long) -> Unit): File {
        val expected = fetch(release.sha256Url, cancellation).use { it.body!!.string() }.trim().substringBefore(' ').lowercase()
        require(Regex("[0-9a-f]{64}").matches(expected)) { "The published checksum is not a SHA-256 value." }
        dir.deleteRecursively(); dir.mkdirs()
        val file = File(dir, "BlindPilot-${release.version}.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        fetch(release.apkUrl, cancellation).use { response ->
            val body = response.body!!
            val total = body.contentLength()
            var done = 0L
            body.byteStream().use { input -> file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    cancellation.check()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read); digest.update(buffer, 0, read); done += read
                    progress(done, total)
                }
            } }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != expected) { file.delete(); throw IOException("The download does not match the published checksum. It was deleted and nothing was installed.") }
        return file
    }

    private fun fetch(url: String, cancellation: Cancellation): okhttp3.Response {
        cancellation.check()
        val request = Request.Builder().url(url).build()
        require(request.isHttps || request.url.host in setOf("localhost", "127.0.0.1")) { "Updates are downloaded only over HTTPS." }
        val call = client.newCall(request)
        cancellation.onCancel(call::cancel)
        val response = call.execute()
        if (!response.isSuccessful) { response.close(); throw IOException("Download failed with HTTP ${response.code}.") }
        return response
    }

    companion object {
        /** Compares dotted numeric versions, so 0.10.0 is newer than 0.9.9. */
        fun isNewer(candidate: String, current: String): Boolean {
            fun parts(v: String) = v.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val a = parts(candidate); val b = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }

        /** Streams the verified APK into a package installer session; Android shows its own confirmation. */
        fun install(context: Context, apk: File) {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(context.packageName) }
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                apk.inputStream().use { input -> session.openWrite("base.apk", 0, apk.length()).use { output -> input.copyTo(output); session.fsync(output) } }
                val intent = Intent(context, InstallResultReceiver::class.java)
                // Mutable: the installer adds its status and confirmation intent as extras.
                val sender = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender
                session.commit(sender)
            }
        }
    }
}

/** Opens Android's install confirmation, and reports a failed install. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val controller = org.blindpilot.android.ChatController.get(context)
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { controller.updateStatus("Open BlindPilot to confirm the update.") }
            }
            PackageInstaller.STATUS_SUCCESS -> controller.updateStatus("Update installed.")
            else -> controller.updateStatus("The update was not installed: " + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelled or refused."))
        }
    }
}
