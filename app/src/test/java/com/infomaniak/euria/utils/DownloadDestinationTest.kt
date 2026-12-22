package com.infomaniak.euria.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class DownloadDestinationTest {
    @Test
    fun `full name is kept at exactly 255 bytes including UUID`() {
        val name = "a".repeat(214) + ".pdf"
        val destination = downloadDestinationName(name)
        assertEquals(255, destination.toByteArray().size)
        assertTrue(destination.endsWith("-$name"))
    }

    @Test
    fun `oversized names use only the UUID and extension`() {
        for (name in listOf("a".repeat(215) + ".pdf", "\uD83D\uDE00".repeat(60) + ".\u00e9")) {
            val destination = downloadDestinationName(name)
            val uuid = UUID.fromString(destination.substringBefore('.'))
            assertEquals("$uuid.${name.substringAfterLast('.')}", destination)
        }
    }

    @Test
    fun `extensionless names and oversized suffixes stay within the byte budget`() {
        for (name in listOf("a".repeat(230), "." + "b".repeat(230), "file." + "c".repeat(230))) {
            val destination = downloadDestinationName(name)
            assertEquals(UUID.fromString(destination).toString(), destination)
        }
    }

    @Test
    fun `concurrent downloads use unique flat names with the original filename and extension`() = runBlocking {
        val name = "report #1 50%.tar.gz"
        val destinations = List(16) {
            async(Dispatchers.IO) { downloadDestinationName(name) }
        }.awaitAll()

        assertEquals(16, destinations.toSet().size)
        for (destination in destinations) {
            assertFalse('/' in destination)
            assertTrue(destination.endsWith("-$name"))
            val prefix = destination.removeSuffix("-$name")
            assertEquals(prefix, UUID.fromString(prefix).toString())
        }
    }
}
