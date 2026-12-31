package com.example.core

import java.util.Locale

object FormatUtils {
    /** Formats a 12-digit Contact ID visually as "8472 9163 5102". */
    fun formatContactId(raw: String): String {
        val digits = raw.filter { it.isDigit() }.take(12)
        return digits.chunked(4).joinToString(" ")
    }

    /** Strips formatting whitespace and keeps only digits. */
    fun normalizeContactId(input: String): String = input.filter { it.isDigit() }

    /** Strict validation: exactly 12 digits (zero-padded mod 10^12 Contact IDs may start with 0). */
    fun isValidContactId(input: String): Boolean {
        val digits = normalizeContactId(input)
        return digits.length == 12
    }

    /** Formats bytes into human-readable SI units (B, KB, MB, GB). */
    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    /** Formats duration seconds into mm:ss or hh:mm:ss. */
    fun formatDuration(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return if (h > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    fun formatTimestampShort(epochMillis: Long): String {
        val now = System.currentTimeMillis()
        val diff = (now - epochMillis).coerceAtLeast(0L)
        val mins = diff / 60_000L
        val hours = diff / 3_600_000L
        return when {
            mins < 1 -> "now"
            mins < 60 -> "${mins}m"
            hours < 24 -> java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(epochMillis))
            else -> java.text.SimpleDateFormat("dd MMM", Locale.US).format(java.util.Date(epochMillis))
        }
    }

    fun formatFingerprintGrouped(hex: String): String {
        val clean = hex.lowercase(Locale.US).filter { it in '0'..'9' || it in 'a'..'f' }
        return clean.chunked(4).chunked(4).joinToString("\n") { row -> row.joinToString(" ") }
    }

    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    fun String.hexToBytes(): ByteArray {
        val clean = trim().replace(" ", "").lowercase(Locale.US)
        require(clean.length % 2 == 0 && clean.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Invalid hex string"
        }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
