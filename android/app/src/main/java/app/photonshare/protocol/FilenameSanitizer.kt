package app.photonshare.protocol

import java.text.Normalizer

object FilenameSanitizer {
    private val controlAndBidi = Regex("[\\u0000-\\u001F\\u007F\\u202A-\\u202E\\u2066-\\u2069]")
    private val slashes = Regex("[\\\\/]+")
    private val multiDots = Regex("\\.\\.+")
    private val forbidden = Regex("[<>:\"|?*]")
    private val trimEdge = Regex("^[\\s.]+|[\\s.]+$")
    private val reservedWin = Regex("^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?$", RegexOption.IGNORE_CASE)

    fun sanitizeDisplayName(name: String): String {
        return Normalizer.normalize(name, Normalizer.Form.NFC).replace(controlAndBidi, "")
    }

    fun sanitizeFilename(name: String, index: Int = 0): String {
        var clean = sanitizeDisplayName(name)
        clean = clean.replace(slashes, "_")
        clean = clean.replace(multiDots, "_")
        clean = clean.replace(forbidden, "_")
        clean = clean.replace(trimEdge, "")
        if (clean.isEmpty()) return "file_$index"
        if (reservedWin.matches(clean)) clean = "_$clean"

        if (clean.toByteArray(Charsets.UTF_8).size > 180) {
            val dot = clean.lastIndexOf('.')
            val ext = if (dot > 0) clean.substring(dot).take(32) else ""
            val keep = (180 - ext.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
            var base = if (dot > 0) clean.substring(0, dot) else clean
            while (base.isNotEmpty() && base.toByteArray(Charsets.UTF_8).size > keep) {
                base = base.dropLast(1)
            }
            clean = (base + ext).replace(trimEdge, "").ifEmpty { "file_$index" }
        }
        return clean
    }

    fun extensionOf(name: String): String {
        val safe = sanitizeFilename(name)
        val dot = safe.lastIndexOf('.')
        if (dot <= 0 || dot == safe.length - 1) return ""
        return safe.substring(dot + 1).lowercase().take(16)
    }
}
