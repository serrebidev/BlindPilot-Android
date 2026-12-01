package org.blindpilot.android.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class UpdaterTest {
    private lateinit var server: MockWebServer
    @Before fun start() { server = MockWebServer(); server.start() }
    @After fun stop() { server.shutdown() }

    private fun latest(tag: String) = MockResponse().setBody("""{"tag_name":"$tag","body":"Notes","assets":[
        {"name":"BlindPilot-Android-$tag.apk","browser_download_url":"${server.url("/apk")}"},
        {"name":"BlindPilot-Android-$tag.apk.sha256","browser_download_url":"${server.url("/sha")}"}]}""")

    @Test fun versionsCompareNumerically() {
        assertTrue(Updater.isNewer("0.10.0", "0.9.9"))
        assertTrue(Updater.isNewer("0.3", "0.2.9"))
        assertFalse(Updater.isNewer("0.2.2", "0.2.2"))
        assertFalse(Updater.isNewer("0.2.1", "0.2.2"))
    }

    @Test fun newerReleaseDownloadsOnlyWhenTheChecksumMatches() {
        val updater = Updater(api = server.url("/latest").toString())
        server.enqueue(latest("v0.2.2"))
        assertNull(updater.check("0.2.2", Cancellation()))
        server.enqueue(latest("v0.3.0"))
        val release = updater.check("0.2.2", Cancellation())!!
        assertEquals("0.3.0", release.version)
        val bytes = "apk bytes".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val dir = Files.createTempDirectory("update").toFile()
        try {
            server.enqueue(MockResponse().setBody("$hash  BlindPilot-Android-v0.3.0.apk\n"))
            server.enqueue(MockResponse().setBody("apk bytes"))
            assertEquals("apk bytes", updater.download(release, dir, Cancellation()) { _, _ -> }.readText())
            server.enqueue(MockResponse().setBody(hash))
            server.enqueue(MockResponse().setBody("tampered"))
            assertThrows(IOException::class.java) { updater.download(release, dir, Cancellation()) { _, _ -> } }
            assertEquals("A rejected download is deleted", 0, dir.listFiles()!!.size)
        } finally { dir.deleteRecursively() }
    }
}
