package com.lumiere.app.music

/**
 * Parses standard and Enhanced LRC (`[mm:ss.xx]`, `[mm:ss.xxx]`, `[hh:mm:ss.xx]`, `<mm:ss.xx>`,
 * multi-timestamp lines, and `[offset:+/-ms]`) into sorted [SyncedLyricLine] entries ready for
 * Media3 `currentPosition` synchronization.
 */
object LrcParser {

    data class ParsedLrc(
        val lines: List<SyncedLyricLine>,
        val offsetMs: Long = 0L,
    )

    private val TWO_PART_TAG = Regex("""^(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?$""")
    private val THREE_PART_TAG = Regex("""^(\d{1,2}):(\d{2}):(\d{2})(?:[.:](\d{1,3}))?$""")
    private val BRACKET_TAG = Regex("""\[([^\]]+)\]""")
    private val WORD_TIME_TAG = Regex("""<(\d{1,3}:\d{1,2}(?::\d{2})?(?:[.:]\d{1,3})?)>""")
    private val OFFSET_TAG = Regex("""^offset\s*:\s*([+-]?\d+)$""", RegexOption.IGNORE_CASE)
    private val META_TAG = Regex("""^(?:ti|ar|al|au|by|length|re|ve|la|id)\s*:.*$""", RegexOption.IGNORE_CASE)

    fun parse(rawLrc: String?): ParsedLrc {
        if (rawLrc.isNullOrBlank()) return ParsedLrc(emptyList(), offsetMs = 0L)

        var offsetMs = 0L
        val entries = ArrayList<RawEntry>()

        for (rawLine in rawLrc.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            val timestamps = ArrayList<Long>()
            var lastTagEnd = 0

            for (match in BRACKET_TAG.findAll(trimmed)) {
                val inner = match.groupValues[1].trim()
                val offsetMatch = OFFSET_TAG.matchEntire(inner)
                if (offsetMatch != null) {
                    offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: offsetMs
                    lastTagEnd = maxOf(lastTagEnd, match.range.last + 1)
                    continue
                }
                if (META_TAG.matches(inner)) {
                    lastTagEnd = maxOf(lastTagEnd, match.range.last + 1)
                    continue
                }
                val parsedMs = parseTimestampToken(inner)
                if (parsedMs != null) {
                    timestamps += parsedMs
                    lastTagEnd = maxOf(lastTagEnd, match.range.last + 1)
                } else {
                    break
                }
            }

            if (timestamps.isEmpty()) continue

            val payloadRaw = trimmed.substring(lastTagEnd)
            val (displayText, words) = parseEnhancedWords(payloadRaw)
            for (ts in timestamps) {
                entries += RawEntry(
                    timeMs = ts,
                    text = displayText,
                    words = words,
                )
            }
        }

        if (entries.isEmpty()) return ParsedLrc(emptyList(), offsetMs = offsetMs)

        if (offsetMs != 0L) {
            for (i in entries.indices) {
                val e = entries[i]
                entries[i] = e.copy(
                    timeMs = (e.timeMs - offsetMs).coerceAtLeast(0L),
                    words = e.words.map { w -> w.copy(timeMs = (w.timeMs - offsetMs).coerceAtLeast(0L)) },
                )
            }
        }

        entries.sortWith(compareBy<RawEntry> { it.timeMs }.thenBy { it.text.isEmpty() })

        // Convert non-empty entries into SyncedLyricLine while using empty break timestamps as end bounds.
        val finalized = ArrayList<SyncedLyricLine>(entries.size)
        for (i in entries.indices) {
            val cur = entries[i]
            if (cur.text.isEmpty()) continue
            var endBound: Long? = null
            for (j in i + 1 until entries.size) {
                val candidate = entries[j]
                if (candidate.timeMs > cur.timeMs) {
                    endBound = (candidate.timeMs - 1L).coerceAtLeast(cur.timeMs)
                    break
                } else if (candidate.text.isNotEmpty() && candidate.timeMs == cur.timeMs) {
                    // Wait until the next later timestamp
                    continue
                }
            }
            finalized += SyncedLyricLine(
                timeMs = cur.timeMs,
                text = cur.text,
                endTimeMs = endBound,
                words = cur.words,
            )
        }

        return ParsedLrc(lines = finalized, offsetMs = offsetMs)
    }

    /** Parses normal plain-text lyrics into clean trimmed non-null lines. */
    fun parsePlainLines(rawPlain: String?): List<String> {
        if (rawPlain.isNullOrBlank()) return emptyList()
        return rawPlain.lineSequence()
            .map { it.trimEnd() }
            .toList()
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
    }

    private fun parseEnhancedWords(rawText: String): Pair<String, List<SyncedLyricWord>> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return "" to emptyList()
        val matches = WORD_TIME_TAG.findAll(trimmed).toList()
        if (matches.isEmpty()) return trimmed to emptyList()

        val words = ArrayList<SyncedLyricWord>(matches.size)
        for (i in matches.indices) {
            val m = matches[i]
            val tMs = parseTimestampToken(m.groupValues[1]) ?: continue
            val textStart = m.range.last + 1
            val textEnd = if (i + 1 < matches.size) matches[i + 1].range.first else trimmed.length
            val chunk = trimmed.substring(textStart, textEnd).trim()
            if (chunk.isNotEmpty()) {
                words += SyncedLyricWord(tMs, chunk)
            }
        }
        val cleanText = MusicMetadataNormalizer.cleanDisplayText(WORD_TIME_TAG.replace(trimmed, " "))
        return cleanText to words
    }

    internal fun parseTimestampToken(token: String): Long? {
        val clean = token.trim()
        THREE_PART_TAG.matchEntire(clean)?.let { m ->
            val hours = m.groupValues[1].toLongOrNull() ?: return null
            val minutes = m.groupValues[2].toLongOrNull() ?: return null
            val seconds = m.groupValues[3].toLongOrNull() ?: return null
            if (minutes !in 0..59 || seconds !in 0..59) return null
            val millis = fracToMillis(m.groupValues[4])
            return (hours * 3_600_000L) + (minutes * 60_000L) + (seconds * 1_000L) + millis
        }
        TWO_PART_TAG.matchEntire(clean)?.let { m ->
            val minutes = m.groupValues[1].toLongOrNull() ?: return null
            val seconds = m.groupValues[2].toLongOrNull() ?: return null
            if (seconds !in 0..59) return null
            val millis = fracToMillis(m.groupValues[3])
            return (minutes * 60_000L) + (seconds * 1_000L) + millis
        }
        return null
    }

    private fun fracToMillis(rawFrac: String): Long {
        if (rawFrac.isEmpty()) return 0L
        return rawFrac.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
    }

    private data class RawEntry(
        val timeMs: Long,
        val text: String,
        val words: List<SyncedLyricWord>,
    )
}
