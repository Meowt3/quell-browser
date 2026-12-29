package org.quell.browser.passwords

import android.os.SystemClock
import java.security.SecureRandom

/**
 * Single-use, short-lived in-process handoff for autofill credentials.
 * Secrets never pass through Intent extras, Bundles, clipboard, disk, or logs.
 */
internal object AutofillBridge {
    private const val TTL_MS = 60_000L
    private val rng = SecureRandom()

    class Grant(
        val tabId: Long,
        val isPrivate: Boolean,
        val origin: String,
        val user: String,
        private val passChars: CharArray
    ) {
        fun passwordString(): String = String(passChars)
        fun wipe() {
            passChars.fill('\u0000')
        }
    }

    private class Pending(
        val tabId: Long,
        val isPrivate: Boolean,
        val origin: String,
        val expiresAt: Long,
        var user: String? = null,
        var passChars: CharArray? = null
    ) {
        fun clear() {
            user = null
            passChars?.fill('\u0000')
            passChars = null
        }
    }

    private var activeToken: String? = null
    private var activePending: Pending? = null

    @Synchronized
    fun begin(tabId: Long, isPrivate: Boolean, origin: String): String {
        activePending?.clear()
        val raw = ByteArray(16)
        rng.nextBytes(raw)
        val token = buildString(32) {
            for (b in raw) {
                val v = b.toInt() and 0xFF
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0x0F])
            }
        }
        activeToken = token
        activePending = Pending(tabId, isPrivate, origin, SystemClock.elapsedRealtime() + TTL_MS)
        return token
    }

    @Synchronized
    fun expect(token: String?): Pair<Long, String>? {
        val cur = activePending ?: return null
        if (token == null || token != activeToken || SystemClock.elapsedRealtime() >= cur.expiresAt) {
            cur.clear()
            activeToken = null
            activePending = null
            return null
        }
        return cur.tabId to cur.origin
    }

    @Synchronized
    fun fulfill(token: String, user: String, password: String): Boolean {
        val cur = activePending ?: return false
        if (token != activeToken || SystemClock.elapsedRealtime() >= cur.expiresAt) {
            cur.clear()
            activeToken = null
            activePending = null
            return false
        }
        cur.passChars?.fill('\u0000')
        cur.user = user
        cur.passChars = password.toCharArray()
        return true
    }

    @Synchronized
    fun consume(token: String?): Grant? {
        val cur = activePending ?: return null
        activePending = null
        val match = token != null && token == activeToken
        activeToken = null
        val user = cur.user
        val pass = cur.passChars
        if (!match || user == null || pass == null || SystemClock.elapsedRealtime() >= cur.expiresAt) {
            cur.clear()
            return null
        }
        return Grant(cur.tabId, cur.isPrivate, cur.origin, user, pass)
    }

    class SaveGrant(
        val origin: String,
        val user: String,
        private val passChars: CharArray
    ) {
        fun passwordString(): String = String(passChars)
        fun wipe() {
            passChars.fill('\u0000')
        }
    }

    private class PendingSave(
        val origin: String,
        val user: String,
        var passChars: CharArray?,
        val expiresAt: Long
    ) {
        fun clear() {
            passChars?.fill('\u0000')
            passChars = null
        }
    }

    private var activeSaveToken: String? = null
    private var activePendingSave: PendingSave? = null

    @Synchronized
    fun beginSave(origin: String, user: String, passChars: CharArray): String {
        activePendingSave?.clear()
        val raw = ByteArray(16)
        rng.nextBytes(raw)
        val token = buildString(32) {
            for (b in raw) {
                val v = b.toInt() and 0xFF
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0x0F])
            }
        }
        activeSaveToken = token
        activePendingSave = PendingSave(origin, user, passChars.copyOf(), SystemClock.elapsedRealtime() + 90_000L)
        return token
    }

    @Synchronized
    fun expectSave(token: String?): String? {
        val cur = activePendingSave ?: return null
        if (token == null || token != activeSaveToken || SystemClock.elapsedRealtime() >= cur.expiresAt) {
            cur.clear()
            activeSaveToken = null
            activePendingSave = null
            return null
        }
        return cur.origin
    }

    @Synchronized
    fun consumeSave(token: String?): SaveGrant? {
        val cur = activePendingSave ?: return null
        activePendingSave = null
        val match = token != null && token == activeSaveToken
        activeSaveToken = null
        val pass = cur.passChars
        if (!match || pass == null || SystemClock.elapsedRealtime() >= cur.expiresAt) {
            cur.clear()
            return null
        }
        return SaveGrant(cur.origin, cur.user, pass)
    }

    @Synchronized
    fun cancelSave(token: String) {
        if (token == activeSaveToken) {
            activePendingSave?.clear()
            activeSaveToken = null
            activePendingSave = null
        }
    }

    @Synchronized
    fun cancel(token: String) {
        if (token == activeToken) {
            activePending?.clear()
            activeToken = null
            activePending = null
        }
    }
}
