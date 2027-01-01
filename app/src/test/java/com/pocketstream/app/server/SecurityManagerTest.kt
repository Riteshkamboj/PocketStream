package com.pocketstream.app.server

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class SecurityManagerTest {

    @Test
    fun pinAuthIssuesAndValidatesToken() {
        val sm = SecurityManager(initialPin = "654321", requirePin = true)
        assertNull(sm.authenticateWithPin("000000"))
        val token = sm.authenticateWithPin("654321")
        assertNotNull(token)
        assertTrue(sm.isTokenValid(token))
        sm.revokeToken(token!!)
        assertFalse(sm.isTokenValid(token))
    }

    @Test
    fun sanitizesStaticWebPlayerAssetsAgainstTraversal() {
        assertEquals("web-player/index.html", SecurityManager.sanitizeAssetPath("/"))
        assertEquals("web-player/player.js", SecurityManager.sanitizeAssetPath("/player.js?v=1"))
        assertNull(SecurityManager.sanitizeAssetPath("/../AndroidManifest.xml"))
        assertNull(SecurityManager.sanitizeAssetPath("/../../etc/passwd"))
        assertNull(SecurityManager.sanitizeAssetPath("/player.js\u0000.png"))
        assertNull(SecurityManager.sanitizeAssetPath("/unknown.html"))
    }

    @Test
    fun allowsLanAddressesAndRejectsPublicIps() {
        assertTrue(SecurityManager.isLocalNetworkAddress(InetAddress.getByName("192.168.43.10")))
        assertTrue(SecurityManager.isLocalNetworkAddress(InetAddress.getByName("10.0.0.5")))
        assertTrue(SecurityManager.isLocalNetworkAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(SecurityManager.isLocalNetworkAddress(InetAddress.getByName("8.8.8.8")))
    }
}
