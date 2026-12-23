package com.infomaniak.euria.utils

import com.infomaniak.euria.utils.WebViewUtils.Companion.resolveDownloadFilename
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadFilenameTest {
    @Test
    fun `quoted header filename takes precedence and preserves embedded semicolons`() {
        val header = """attachment; filename="report; final.pdf"; size=123"""
        assertEquals("report; final.pdf", resolveDownloadFilename(header, "suggested.pdf", "path.pdf"))
    }

    @Test
    fun `blank header filenames fall back to the suggested filename`() {
        for (value in listOf("filename=\"\"", "filename=\"   \"", "filename*=UTF-8''%20")) {
            assertEquals("report.pdf", resolveDownloadFilename("attachment; $value", "report.pdf", "download"))
        }
    }

    @Test
    fun `extended filename takes precedence and is sanitized after decoding`() {
        val header = "attachment; filename=report.pdf; filename*=UTF-8''caf%C3%A9%2Freport%201.pdf"
        assertEquals("caf\u00e9_report 1.pdf", resolveDownloadFilename(header, "suggested.pdf", "download"))
    }

    @Test
    fun `explicit download keeps the inline filename`() {
        assertEquals("file.pdf", resolveDownloadFilename("inline; filename=\"file.pdf\"", null, "download"))
    }

    @Test
    fun `suggested filename is trimmed and sanitized before use`() {
        assertEquals("folder_sub_report_2F.pdf", resolveDownloadFilename("", " folder/sub\\report%2F.pdf ", "path.pdf"))
    }

    @Test
    fun `invalid header and suggestion fall back to a sanitized path segment`() {
        assertEquals("report_1.pdf", resolveDownloadFilename("attachment; filename=\"..\"", " . ", "report:1.pdf"))
    }

    @Test
    fun `missing or unusable filenames fall back to download`() {
        assertEquals("download", resolveDownloadFilename("", null, null))
        assertEquals("download", resolveDownloadFilename("attachment", "  ", ".."))
    }
}
