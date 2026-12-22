/*
 * Infomaniak Euria - Android
 * Copyright (C) 2026 Infomaniak Network SA
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.infomaniak.euria.webview

import com.infomaniak.euria.utils.extensions.escapeForJavascriptString
import com.infomaniak.euria.utils.extensions.isAllowedUpgradeUrl
import com.infomaniak.euria.utils.extensions.trustedDownloadUrlOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JavascriptBridgeSecurityTest {

    @Test
    fun `cooldown blocks double taps and limits distinct downloads until expiry`() {
        val cooldown = DownloadCooldown()
        assertTrue(cooldown.tryStart("first", 0))
        assertFalse(cooldown.tryStart("first", 1499))
        assertTrue(cooldown.tryStart("second", 1499))
        assertFalse(cooldown.tryStart("third", 1499))
        assertTrue(cooldown.tryStart("first", 1500))
    }

    @Test
    fun `only direct main frame user gestures can start downloads`() {
        assertTrue(isUserDownloadNavigation(isMainFrame = true, hasGesture = true, isRedirect = false))
        assertFalse(isUserDownloadNavigation(isMainFrame = true, hasGesture = false, isRedirect = false))
        assertFalse(isUserDownloadNavigation(isMainFrame = true, hasGesture = true, isRedirect = true))
    }

    @Test
    fun `subframes never initiate native downloads even with a gesture`() {
        for (gesture in listOf(true, false)) {
            for (redirect in listOf(true, false)) {
                assertFalse(isUserDownloadNavigation(isMainFrame = false, hasGesture = gesture, isRedirect = redirect))
            }
        }
    }

    @Test
    fun `downloads require the configured HTTPS origin and download path`() {
        val origin = "https://euria.infomaniak.com".toHttpUrl()
        val valid = "https://euria.infomaniak.com:443/files/1/download?version=2#euria-filename=test.pdf"
        assertEquals(valid.toHttpUrl(), valid.trustedDownloadUrlOrNull(origin))

        listOf(
            "http://euria.infomaniak.com/download",
            "http://euria.infomaniak.com:443/download",
            "https://euria.infomaniak.com:8443/download",
            "https://euria.infomaniak.com.example.org/download",
            "https://euria.infomaniak.com@other.example/download",
            "https://euria.infomaniak.com/chat?path=/download",
            "not a url",
        ).forEach { assertNull(it, it.trustedDownloadUrlOrNull(origin)) }
    }

    @Test
    fun `escapeForJavascriptString escapes executable delimiters`() {
        val query = """chat\"><script>\path""" + "\n"

        assertEquals(
            """chat\u005C\u0022\u003E\u003Cscript\u003E\u005Cpath\u000A""",
            query.escapeForJavascriptString(),
        )
    }

    @Test
    fun `escapeForJavascriptString preserves safe query characters`() {
        assertEquals("/chat?id=123&mode=voice", "/chat?id=123&mode=voice".escapeForJavascriptString())
    }

    @Test
    fun `isAllowedUpgradeUrl accepts any subdomain of infomaniak com`() {
        assertTrue("https://manager.infomaniak.com/v3/mobile_login?url=%2Fupgrade".isAllowedUpgradeUrl())
        assertTrue("https://shop.infomaniak.com/order".isAllowedUpgradeUrl())
    }

    @Test
    fun `isAllowedUpgradeUrl accepts any subdomain of infomaniak ch in preprod`() {
        assertTrue("https://manager.preprod.dev.infomaniak.ch/v3/upgrade".isAllowedUpgradeUrl())
    }

    @Test
    fun `isAllowedUpgradeUrl rejects untrusted URL variants`() {
        assertFalse("http://manager.infomaniak.com/upgrade".isAllowedUpgradeUrl())
        assertFalse("https://manager.infomaniak.com.evil.example/upgrade".isAllowedUpgradeUrl())
        assertFalse("https://manager.infomaniak.com@evil.example/upgrade".isAllowedUpgradeUrl())
        assertFalse("https://notinfomaniak.com/upgrade".isAllowedUpgradeUrl())
        assertFalse("not a url".isAllowedUpgradeUrl())
    }
}
