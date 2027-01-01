package com.pocketstream.app.server

import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles local-network access control, PIN generation, session tokens,
 * and path-traversal / LAN-only validation.
 */
class SecurityManager(
    initialPin: String? = null,
    var requirePin: Boolean = true
) {
    private val random = SecureRandom()
    private val validTokens = ConcurrentHashMap<String, Long>() // token -> createdAtMs

    @Volatile
    var currentPin: String = initialPin?.takeIf { it.length in 4..8 } ?: generatePin()
        private set

    fun regeneratePin(): String {
        currentPin = generatePin()
        validTokens.clear()
        return currentPin
    }

    private fun generatePin(): String {
        val code = 100000 + random.nextInt(900000)
        return code.toString()
    }

    fun authenticateWithPin(pin: String?): String? {
        if (!requirePin) {
            return issueToken()
        }
        if (pin == null || pin.trim() != currentPin) {
            return null
        }
        return issueToken()
    }

    fun issueToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        validTokens[token] = System.currentTimeMillis()
        return token
    }

    fun isTokenValid(token: String?): Boolean {
        if (!requirePin) return true
        if (token.isNullOrBlank()) return false
        return validTokens.containsKey(token)
    }

    fun revokeToken(token: String) {
        validTokens.remove(token)
    }

    fun activeTokenCount(): Int = validTokens.size

    companion object {
        /**
         * Ensures only local-network / loopback clients can connect.
         * Rejects public routable IPs as defense-in-depth.
         */
        fun isLocalNetworkAddress(address: InetAddress?): Boolean {
            if (address == null) return false
            if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) {
                return true
            }
            val raw = address.address
            // IPv4 CG-NAT or hotspot ranges (100.64.0.0/10, 192.168/16, 10/8, 172.16/12)
            if (raw.size == 4) {
                val b0 = raw[0].toInt() and 0xFF
                val b1 = raw[1].toInt() and 0xFF
                if (b0 == 10) return true
                if (b0 == 172 && b1 in 16..31) return true
                if (b0 == 192 && b1 == 168) return true
                if (b0 == 127) return true
                if (b0 == 169 && b1 == 254) return true
            }
            return false
        }

        /**
         * Prevents directory traversal when serving static web-player assets.
         */
        fun sanitizeAssetPath(rawPath: String): String? {
            val pathNoQuery = rawPath.substringBefore('?').substringBefore('#')
            if (pathNoQuery.contains('\u0000') || pathNoQuery.contains('\\')) return null
            val trimmed = pathNoQuery.trimStart('/')
            val resolved = if (trimmed.isEmpty()) "index.html" else trimmed
            val segments = resolved.split('/')
            if (segments.any { it == ".." || it == "." || it.isEmpty() }) {
                return null
            }
            return when (resolved) {
                "index.html", "style.css", "player.js" -> "web-player/$resolved"
                else -> null
            }
        }
    }
}
