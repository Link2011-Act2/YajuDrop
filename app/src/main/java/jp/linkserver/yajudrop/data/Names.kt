package jp.linkserver.yajudrop.data

internal fun String.utf8Prefix(max: Int): String {
    var n = 0
    var end = 0
    while (end < length) {
        val cp = codePointAt(end)
        n += when (cp) {
            in 0..127 -> 1
            in 128..2047 -> 2
            in 2048..65535 -> 3
            else -> 4
        }
        if (n > max) break
        end += Character.charCount(cp)
    }
    return substring(0, end)
}

private fun Char.isDisplayControl() = isISOControl() || this == '\u061c' || this in '\u200e'..'\u200f' ||
    this in '\u2028'..'\u202e' || this in '\u2066'..'\u2069'

/** Keep the alias on one line without breaking an emoji at the UI's UTF-16 limit. */
internal fun String.aliasInput(limit: Int = 32) = filterNot { it.isDisplayControl() }
    .take(limit).dropLastWhile { it.isHighSurrogate() }

/** Show the same normalized name that we will use for a download. Preserve its suffix for review. */
internal fun String.displayFileName() = map {
    if (it in "\\/:*?\"<>|" || it.isDisplayControl()) '_'
    else it
}.joinToString("").trim().trim('.').ifBlank { "file" }

/** Keep the extension while leaving space for MediaStore's pending prefix and numeric suffix. */
internal fun safeName(original: String, used: MutableSet<String>): String {
    val name = original.displayFileName()
    val extension = name.lastIndexOf('.').let { if (it > 0 && name.length - it <= 24) name.substring(it) else "" }
    var stem = name.removeSuffix(extension)
    var index = 0
    while (true) {
        val suffix = (if (index == 0) "" else " ($index)") + extension
        val candidate = stem.utf8Prefix(210 - suffix.toByteArray().size) + suffix
        if (used.add(candidate.lowercase())) return candidate
        if (index == 0) {
            val previous = Regex(" \\(([0-9]{1,6})\\)$").find(stem)
            if (previous != null && previous.range.first > 0) {
                index = previous.groupValues[1].toInt()
                stem = stem.substring(0, previous.range.first)
            }
        }
        index++
    }
}
