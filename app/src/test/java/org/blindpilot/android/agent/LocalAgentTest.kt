package org.blindpilot.android.agent

import org.blindpilot.android.core.Cancellation
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalAgentTest {
    @get:Rule val folder = TemporaryFolder()
    private fun archive(vararg names: String) = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { zip -> names.forEach { zip.putNextEntry(ZipEntry(it)); if (!it.endsWith("/")) zip.write(it.toByteArray()); zip.closeEntry() } } }.toByteArray()

    @Test fun projectSurvivesExportAndImport() {
        val source = folder.newFolder("source")
        source.resolve("src").mkdirs(); source.resolve("src/a.txt").writeText("hello"); source.resolve("empty").mkdirs()
        val out = ByteArrayOutputStream()
        assertEquals(1, LocalAgent.zip(source, out, Cancellation()))
        val target = folder.newFolder("target")
        assertEquals(1, LocalAgent.unzip(ByteArrayInputStream(out.toByteArray()), target, Cancellation()))
        assertEquals("hello", target.resolve("src/a.txt").readText())
        assertTrue(target.resolve("empty").isDirectory)
    }

    @Test fun archiveCannotWriteOutsideTheProject() {
        val target = folder.newFolder("target2")
        for (name in listOf("../evil.txt", "a/../../evil.txt", "..\\evil.txt"))
            assertThrows(name, IllegalArgumentException::class.java) { LocalAgent.unzip(ByteArrayInputStream(archive(name)), target, Cancellation()) }
        assertFalse(folder.root.resolve("evil.txt").exists())
        assertThrows(IllegalArgumentException::class.java) { LocalAgent.unzip(ByteArrayInputStream("not a zip".toByteArray()), target, Cancellation()) }
    }

    @Test fun projectNamesStayInsideTheWorkspace() {
        assertEquals("My app", LocalAgent.projectName(" My app "))
        for (name in listOf("", "..", ".git", "a/b", "a\\b", "a:b")) assertThrows(IllegalArgumentException::class.java) { LocalAgent.projectName(name) }
    }
}
