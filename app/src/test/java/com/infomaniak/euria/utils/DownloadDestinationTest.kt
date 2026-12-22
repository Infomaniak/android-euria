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
