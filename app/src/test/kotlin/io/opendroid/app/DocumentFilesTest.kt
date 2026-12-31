package io.opendroid.app

import java.io.File
import java.io.IOException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DocumentFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun fileNameAndLibraryFilteringKeepSuffixAndDeduplicatePaths() {
        assertEquals("a_b.APK", "a/b.APK".asLibraryFileName("apk"))
        assertEquals("file_name.zip", "file name".asLibraryFileName("zip"))
        val local = folder.newFile("service.zip")
        val downloads = folder.newFolder("downloads")
        val accepted = File(downloads, "gapps.ZIP").apply { createNewFile() }
        val ignored = File(downloads, "other.zip").apply { createNewFile() }
        val snapshot = listOf(accepted, ignored, local, accepted)
        assertEquals(listOf(accepted, local), folder.root.libraryFiles("zip", snapshot) {
            it.name.contains("gapps")
        })
    }

    @Test
    fun importPublishesCompleteFilesAndKeepsPreviousDataOnFailureOrCancellation() = runTest {
        val destination = folder.newFile("example.apk")
        destination.writeText("original")
        val failed = runCatching {
            destination.replaceFromStaging {
                it.writeText("partial")
                throw IOException("read failed")
            }
        }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertEquals("original", destination.readText())
        val job = launch {
            destination.replaceFromStaging {
                it.writeText("not yet published")
                cancel()
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("original", destination.readText())

        val bytes = ByteArray(600000) { (it % 251).toByte() }
        val length = destination.replaceFromStaging { pending ->
            bytes.inputStream().use { it.copyCancellableTo(pending) }
            assertEquals("original", destination.readText())
            pending.length()
        }
        assertEquals(bytes.size.toLong(), length)
        assertTrue(bytes.contentEquals(destination.readBytes()))
        assertFalse(folder.root.listFiles().orEmpty().any { it.name.endsWith(".part") })
    }
}
