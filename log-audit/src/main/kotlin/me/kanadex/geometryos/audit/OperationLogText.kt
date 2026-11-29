// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.audit

import java.time.Instant
import java.time.format.DateTimeFormatterBuilder

/*
 * Formats host operation events for archived text. Continuation lines carry
 * their event prefix so a time-ordered excerpt remains attributable.
 */
object OperationLogText {
    private const val MESSAGE_LIMIT = 8 * 1024
    private const val STACK_LIMIT = 128 * 1024
    private val timestamps = DateTimeFormatterBuilder().appendInstant(3).toFormatter()

    fun event(
        atMillis: Long,
        recordId: Long,
        sequence: Int,
        stage: String,
        name: String,
        message: String,
        failure: Throwable? = null,
    ): String = buildString {
        val level = if (failure != null || name == "failed") "ERROR" else "INFO"
        val prefix = "[${timestamps.format(Instant.ofEpochMilli(atMillis))}] [$level] " +
            "[record=$recordId seq=$sequence] [$stage/$name] "
        appendBlock(prefix, message, MESSAGE_LIMIT)
        failure?.let { appendBlock(prefix, it.stackTraceToString(), STACK_LIMIT, continuation = true) }
    }

    private fun StringBuilder.appendBlock(
        prefix: String,
        value: String,
        limit: Int,
        continuation: Boolean = false,
    ) {
        val end = if (value.length > limit && value[limit - 1].isHighSurrogate()) limit - 1 else limit
        value.take(end).lineSequence().forEachIndexed { index, line ->
            append(prefix)
            if (index > 0 || continuation) append("| ")
            line.forEach { char ->
                append(if ((char.isISOControl() && char != '\t') || Character.getType(char) == Character.FORMAT.toInt()) '\uFFFD' else char)
            }
            append('\n')
        }
        if (value.length > end) append(prefix).appendLine("| …（后续内容已截断）")
    }
}
