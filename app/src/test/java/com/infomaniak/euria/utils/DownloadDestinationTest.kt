package com.infomaniak.euria.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadDestinationTest {
    @get:Rule val downloads = TemporaryFolder()

    @Test
    fun `concurrent allocations keep identical names without reserving the file itself`() = runBlocking {
        val name = "report #1 50%.tar.gz"
        val existing = downloads.newFile(name)
        existing.writeText("original")
        val destinations = List(16) {
            async(Dispatchers.IO) { allocateDownloadDestination(downloads.root, name) }
        }.awaitAll()

        assertEquals(16, destinations.toSet().size)
        for (destination in destinations) {
            assertEquals(name, destination.name)
            assertEquals(downloads.root, destination.parentFile.parentFile)
            assertFalse(destination.exists())
            assertTrue(destination.createNewFile())
        }
        assertEquals("original", existing.readText())
    }
}
