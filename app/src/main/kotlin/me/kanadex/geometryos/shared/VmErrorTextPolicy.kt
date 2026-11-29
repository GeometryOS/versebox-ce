// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.shared

/*
 * Prepares untrusted VM diagnostics for compact text surfaces. Callers keep
 * the same line cap in Text and use the returned content and character bound.
 */
object VmErrorTextPolicy {
    data class Preview(val text: String, val maxLines: Int)

    fun preview(text: String, maxLines: Int = 3, maxCharacters: Int = 350): Preview {
        require(maxLines > 0)
        require(maxCharacters > 0)
        val output = StringBuilder(minOf(text.length, maxCharacters + 1))
        var offset = 0
        var count = 0
        var truncated = false
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            offset += Character.charCount(codePoint)
            if (count == maxCharacters) {
                truncated = true
                break
            }
            count++
            when {
                codePoint == '\r'.code -> {
                    if (offset < text.length && text[offset] == '\n') offset++
                    output.append('\n')
                }
                codePoint == '\n'.code || codePoint == '\t'.code -> output.appendCodePoint(codePoint)
                Character.isISOControl(codePoint) || isDirectionOverride(codePoint) -> output.append('\uFFFD')
                else -> output.appendCodePoint(codePoint)
            }
        }
        if (truncated) output.append('…')
        return Preview(output.toString(), maxLines)
    }

    private fun isDirectionOverride(codePoint: Int): Boolean =
        codePoint in 0x202A..0x202E || codePoint in 0x2066..0x2069 ||
            codePoint == 0x200E || codePoint == 0x200F || codePoint == 0x061C
}
