/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import android.content.Context
import android.provider.CallLog
import com.chiller3.bcr.output.CallDirection
import com.chiller3.bcr.output.PhoneNumber
import com.google.i18n.phonenumbers.PhoneNumberUtil

data class ResolvedPhoneNumber(
    val raw: String,
    val display: String,
    val filenameComponent: String,
)

object HeadlessCallLogResolver {
    internal data class Row(val number: String?, val date: Long, val type: Int)

    internal fun resolveRecentNumber(context: Context, call: RecorderCall): ResolvedPhoneNumber? {
        val raw = resolveRawNumber(call) { dates, type ->
            val rows = queryCallLog(context, dates, type)
            if (rows.isNullOrEmpty()) queryShellRows(dates, type) ?: rows else rows
        }
        return raw?.let { createResolvedNumber(context, it) }
    }

    internal fun resolveRawNumber(
        call: RecorderCall,
        retry: () -> Unit = { Thread.sleep(RETRY_DELAY_MS) },
        lookup: (LongRange, Int) -> List<Row>?,
    ): String? {
        // Only number-bearing phone events are session evidence. An arbitrary tel:
        // URI from dumpsys may belong to a historical call or another subscription.
        normalizeCandidate(call.number)?.let { return it }
        val type = when (call.direction) {
            CallDirection.IN -> CallLog.Calls.INCOMING_TYPE
            CallDirection.OUT -> CallLog.Calls.OUTGOING_TYPE
            else -> return null
        }
        // Use the first ring for incoming calls, not the (possibly much later)
        // audio start. Retries must never widen the window into adjacent calls.
        val earliest = maxOf(call.observedAt - WINDOW_BEFORE_MS, (call.previousEnd ?: 0L) + 1)
        val latest = minOf(call.observedAt + WINDOW_AFTER_MS, call.endedAt)
        val dates = earliest..latest
        if (dates.isEmpty()) return null
        repeat(MAX_ATTEMPTS) { attempt ->
            val rows = lookup(dates, type)?.filter { it.type == type && it.date in dates }
                ?: return null
            if (rows.isNotEmpty()) return normalizeCandidate(rows.singleOrNull()?.number)
            if (attempt < MAX_ATTEMPTS - 1) retry()
        }
        return null
    }

    private fun queryCallLog(context: Context, dates: LongRange, type: Int): List<Row>? {
        return try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI.buildUpon()
                    .appendQueryParameter(CallLog.Calls.LIMIT_PARAM_KEY, "2")
                    .build(),
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE),
                "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} <= ? AND ${CallLog.Calls.TYPE} = ?",
                arrayOf(dates.first.toString(), dates.last.toString(), type.toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(Row(cursor.getString(0), cursor.getLong(1), cursor.getInt(2)))
                    }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryShellRows(dates: LongRange, type: Int): List<Row>? {
        val result = try {
            ShellCommandRunner.run(
                "content", "query",
                "--uri", "${CallLog.Calls.CONTENT_URI}?limit=2",
                "--projection", "number:date:type",
                "--sort", "date DESC",
                "--where", "date >= ${dates.first} AND date <= ${dates.last} AND type = $type",
                timeoutMs = 7_500,
            )
        } catch (_: Exception) {
            return null
        }
        if (result.exitCode != 0) return null
        return parseShellRows(result.stdout).map { row ->
            Row(
                row["number"],
                row["date"]?.toLongOrNull() ?: return null,
                row["type"]?.toIntOrNull() ?: return null,
            )
        }
    }

    private fun parseShellRows(output: String): List<Map<String, String>> {
        val rows = mutableListOf<Map<String, String>>()

        for (line in output.lineSequence()) {
            if (!line.startsWith("Row:")) {
                continue
            }

            val payload = line.substringAfter(' ').substringAfter(' ')
            val map = linkedMapOf<String, String>()

            for (part in payload.split(", ")) {
                val separator = part.indexOf('=')
                if (separator <= 0) {
                    continue
                }

                val key = part.substring(0, separator).trim()
                val value = part.substring(separator + 1).trim()
                map[key] = value
            }

            if (map.isNotEmpty()) {
                rows.add(map)
            }
        }

        return rows
    }

    private fun createResolvedNumber(context: Context, rawNumber: String): ResolvedPhoneNumber? {
        val cleaned = normalizeCandidate(rawNumber) ?: return null
        if (cleaned.isEmpty()) {
            return null
        }

        val display = try {
            val number = PhoneNumber(cleaned)
            number.format(context, PhoneNumberUtil.PhoneNumberFormat.E164) ?: number.toString()
        } catch (_: Exception) {
            cleaned
        }

        val filenameComponent = sanitizeForFilename(display)
        if (filenameComponent.isEmpty()) {
            return null
        }

        return ResolvedPhoneNumber(
            raw = cleaned,
            display = display,
            filenameComponent = filenameComponent,
        )
    }

    private fun normalizeCandidate(rawNumber: String?): String? {
        val cleaned = rawNumber?.trim().orEmpty()
        if (cleaned.isEmpty() || cleaned.equals("null", ignoreCase = true)) {
            return null
        }

        if (cleaned.count(Char::isDigit) < 2) {
            return null
        }

        return cleaned
    }

    private fun sanitizeForFilename(value: String): String {
        val sanitized = buildString {
            for (c in value) {
                when {
                    c.isLetterOrDigit() -> append(c)
                    c == '+' || c == '-' || c == '_' -> append(c)
                }
            }
        }.trim('_')

        return sanitized.take(MAX_FILENAME_COMPONENT_LENGTH)
    }

    private const val WINDOW_BEFORE_MS = 5_000L
    private const val WINDOW_AFTER_MS = 2_000L
    private const val RETRY_DELAY_MS = 500L
    private const val MAX_ATTEMPTS = 4
    private const val MAX_FILENAME_COMPONENT_LENGTH = 32
}
