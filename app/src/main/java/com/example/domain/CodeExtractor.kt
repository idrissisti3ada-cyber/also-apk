package com.example.domain

enum class AppCaseMode(
    val id: String,
    val displayName: String,
    val defaultUrl: String
) {
    MYCODE_G7F(
        id = "mycode_g7f",
        displayName = "MyCodeG7f",
        defaultUrl = "https://shop2game.com"
    ),
    GARENA_CODE(
        id = "garena_code",
        displayName = "garenaCode",
        defaultUrl = "https://reward.ff.garena.com"
    ),
    BOTH(
        id = "both",
        displayName = "Both",
        defaultUrl = "https://shop2game.com"
    );

    companion object {
        fun fromId(id: String?): AppCaseMode {
            return entries.firstOrNull { it.id == id } ?: MYCODE_G7F
        }
    }
}

enum class SourceApp(
    val displayName: String,
    val packages: Set<String>
) {
    WHATSAPP(
        displayName = "WhatsApp",
        packages = setOf("com.whatsapp", "com.whatsapp.w4b")
    ),
    INSTAGRAM(
        displayName = "Instagram",
        packages = setOf("com.instagram.android")
    ),
    OCR(
        displayName = "Screen OCR",
        packages = emptySet()
    ),
    TEAM_CODE(
        displayName = "TeamCode",
        packages = emptySet()
    );

    companion object {
        fun fromPackageName(packageName: String): SourceApp? {
            return entries.firstOrNull { packageName in it.packages }
        }
    }
}

object CodeExtractor {
    private val linePrefixRegex = Regex("^(\\d{1,3})\\s*([.\\-)])\\s*(.+)$")
    private val tokenPrefixRegex = Regex("^(\\d{1,3})([.\\-)])(.+)$")
    private val segmentLabelPrefixRegex = Regex("^\\s*\\d{1,3}\\s*[:.\\-)]\\s*(.+)$")
    private val standaloneLabelPrefixRegex = Regex("^\\s*\\d{1,3}\\s*[:.\\-)]\\s*$")
    private val timestampOnlyRegex = Regex("^\\d{1,2}:\\d{2}(?:\\s?[APap][Mm])?$")
    private val timestampInlineRegex = Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s?[APap][Mm])?\\b")
    private val dateInlineRegex = Regex("\\b\\d{1,2}[/-]\\d{1,2}[/-]\\d{2,4}\\b")
    private val urlRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val proseWordRegex = Regex("\\b[A-Za-z]*[a-z][A-Za-z]*\\b")
    private val whitespaceRegex = Regex("\\s+")
    private val numericSeparatorBreakRegex = Regex("[A-Za-z\\p{L}]+")
    private val suspectLabelDigitWhitespaceRegex =
        Regex("^(?:[A-Z]{3,}\\s+\\d{5,}|\\d{5,}\\s+[A-Z]{3,})$")
    private val pureUpperWordPrefixWithSpaceDigitsRegex =
        Regex("(?:^|\\s)[A-Z]{3,}\\s+\\d{5,}(?:\\s|$)")

    // Matches 7-digit spans possibly separated by dots/spaces/dashes in the middle (e.g. "123........4567" or "1.2.3.4.5.6.7")
    private val teamCodeCandidateRegex = Regex("(?<!\\d)(?:\\d[\\.\\-\\s]{0,12}){6}\\d(?!\\d)")

    fun extractCodes(
        text: CharSequence?,
        mode: AppCaseMode = AppCaseMode.GARENA_CODE
    ): List<String> {
        return when (mode) {
            AppCaseMode.MYCODE_G7F -> extractNumericCodes(text)
            AppCaseMode.GARENA_CODE -> extractGarenaCodes(text)
            AppCaseMode.BOTH -> {
                val numeric = extractNumericCodes(text)
                val garena = extractGarenaCodes(text)
                if (numeric.isEmpty()) return garena
                if (garena.isEmpty()) return numeric
                val combined = LinkedHashSet<String>(numeric.size + garena.size)
                combined.addAll(numeric)
                combined.addAll(garena)
                combined.toList()
            }
        }
    }

    /**
     * Strict OCR extractor that operates on individual ML Kit text lines within a single
     * cohesive text block. Avoids stitching unrelated blocks across the screen together.
     */
    fun extractCodesFromOcrBlocks(
        blockLinesList: List<List<String>>,
        mode: AppCaseMode
    ): List<String> {
        if (blockLinesList.isEmpty()) return emptyList()
        val found = LinkedHashSet<String>()
        val unmatchedShortChunks = ArrayList<String>(4)

        for (rawBlockLines in blockLinesList) {
            if (rawBlockLines.isEmpty()) continue
            unmatchedShortChunks.clear()

            for (rawLine in rawBlockLines) {
                val line = stripTimestampsAndUrls(rawLine.trim())
                if (line.isEmpty()) continue

                val lineHits = extractCodes(line, mode)
                if (lineHits.isNotEmpty()) {
                    found.addAll(lineHits)
                    unmatchedShortChunks.clear()
                } else if (isPlausibleOcrSplitChunk(line)) {
                    unmatchedShortChunks.add(line)
                    if (unmatchedShortChunks.size in 2..4) {
                        val joinedHits = extractCodes(unmatchedShortChunks.joinToString("\n"), mode)
                        if (joinedHits.isNotEmpty()) {
                            found.addAll(joinedHits)
                            unmatchedShortChunks.clear()
                        }
                    } else if (unmatchedShortChunks.size > 4) {
                        unmatchedShortChunks.removeAt(0)
                    }
                } else {
                    unmatchedShortChunks.clear()
                }
            }
        }
        return if (found.isEmpty()) emptyList() else found.toList()
    }

    /**
     * Strict OCR TeamCode extractor operating per ML Kit line/block (including middle dot stripping
     * such as `123........4567`) without cross-screen numeric hallucination.
     */
    fun extractTeamCodesFromOcrBlocks(blockLinesList: List<List<String>>): List<String> {
        if (blockLinesList.isEmpty()) return emptyList()
        val found = LinkedHashSet<String>()
        for (rawBlockLines in blockLinesList) {
            for (rawLine in rawBlockLines) {
                val cleaned = stripTimestampsAndUrls(rawLine.trim())
                if (cleaned.isEmpty()) continue
                val hits = extractTeamCodes(cleaned)
                if (hits.isNotEmpty()) found.addAll(hits)
            }
            if (rawBlockLines.size in 2..3) {
                var totalLen = 0
                for (l in rawBlockLines) totalLen += l.length
                if (totalLen <= 30) {
                    val combinedSameBlock = rawBlockLines.joinToString(" ") { stripTimestampsAndUrls(it.trim()) }
                    if (combinedSameBlock.length <= 28) {
                        val hits = extractTeamCodes(combinedSameBlock)
                        if (hits.isNotEmpty()) found.addAll(hits)
                    }
                }
            }
        }
        return if (found.isEmpty()) emptyList() else found.toList()
    }

    private fun stripTimestampsAndUrls(line: String): String {
        if (line.isEmpty()) return ""
        var hasColon = false
        var hasSlash = false
        var hasDash = false
        var hasH = false
        for (i in 0 until line.length) {
            when (line[i]) {
                ':' -> hasColon = true
                '/' -> hasSlash = true
                '-' -> hasDash = true
                'h', 'H' -> hasH = true
            }
        }
        if (!hasColon && !hasSlash && !hasDash && !hasH) {
            return line.trim()
        }
        var s = line
        if (hasColon && hasSlash && hasH && (s.contains("http://", ignoreCase = true) || s.contains("https://", ignoreCase = true))) {
            s = urlRegex.replace(s, " ")
        }
        if (hasColon) {
            s = timestampInlineRegex.replace(s, " ")
        }
        if (hasSlash || hasDash) {
            s = dateInlineRegex.replace(s, " ")
        }
        return s.trim()
    }

    private fun isPlausibleOcrSplitChunk(line: String): Boolean {
        if (line.length > 22) return false
        var digitOrUpper = 0
        var lowerWords = 0
        for (i in 0 until line.length) {
            val ch = line[i]
            if (ch in '0'..'9' || ch in 'A'..'Z') digitOrUpper++
            if (ch in 'a'..'z') lowerWords++
        }
        return digitOrUpper in 2..10 && lowerWords <= 8
    }

    fun classifyCodeTargetMode(code: String): AppCaseMode? {
        return when {
            isValidNumericCode(code) -> AppCaseMode.MYCODE_G7F
            isValidGarenaCode(code) -> AppCaseMode.GARENA_CODE
            else -> null
        }
    }

    /**
     * Independent TeamCode mode:
     * Extracts 7-digit numeric team codes. If dots (`.`, e.g. up to 8 dots in the middle like `123........4567`)
     * or light separators appear between digits, strips them to recover the clean 7-digit code.
     */
    fun extractTeamCodes(text: CharSequence?): List<String> {
        if (text.isNullOrBlank() || text.length < 7) return emptyList()

        var digitTotal = 0
        var hasNewline = false
        for (i in 0 until text.length) {
            val ch = text[i]
            if (ch in '0'..'9') {
                digitTotal++
            } else if (ch == '\n' || ch == '\r') {
                hasNewline = true
            }
        }
        if (digitTotal < 7) return emptyList()

        // Fast path: exact 7-digit string
        if (text.length == 7 && digitTotal == 7) {
            return listOf(text.toString())
        }

        val found = LinkedHashSet<String>()
        if (!hasNewline) {
            extractTeamCodesFromLine(text.toString(), found)
        } else {
            val str = text.toString()
            var start = 0
            val len = str.length
            while (start <= len) {
                val nl = str.indexOf('\n', start)
                val end = if (nl == -1) len else nl
                if (end - start >= 7) {
                    extractTeamCodesFromLine(str.substring(start, end), found)
                }
                if (nl == -1) break
                start = nl + 1
            }
        }
        return if (found.isEmpty()) emptyList() else found.toList()
    }

    private fun extractTeamCodesFromLine(rawLine: String, out: MutableSet<String>) {
        val cleanedLine = stripTimestampsAndUrls(rawLine.trim())
        if (cleanedLine.length < 7) return
        if (cleanedLine.indexOf(':') != -1 && timestampOnlyRegex.matches(cleanedLine)) return

        // Fast path for pure digits
        if (isAllDigits(cleanedLine)) {
            if (cleanedLine.length == 7) out.add(cleanedLine)
            return
        }

        for (match in teamCodeCandidateRegex.findAll(cleanedLine)) {
            val digits = digitsOnly(match.value)
            if (digits.length == 7) {
                out.add(digits)
            }
        }
    }

    fun isValidTeamCode(code: String): Boolean {
        if (code.length != 7) return false
        return isAllDigits(code)
    }

    /**
     * MyCodeG7f mode:
     * Extracts and cleans 15-16 digit numeric codes, stripping letters, emojis, dots, dashes,
     * and numbering prefixes like 1. / 5- while merging multiline chunks into a single code
     * and keeping separate codes distinct.
     */
    fun extractNumericCodes(text: CharSequence?): List<String> {
        if (text.isNullOrBlank() || text.length < 15) return emptyList()

        var digitTotal = 0
        var hasNewline = false
        for (i in 0 until text.length) {
            val ch = text[i]
            if (ch in '0'..'9') {
                digitTotal++
            } else if (ch == '\n' || ch == '\r') {
                hasNewline = true
            }
        }
        if (digitTotal < 15) return emptyList()

        // Fast path: clean single 15-16 digit code
        if (text.length in 15..16 && digitTotal == text.length) {
            return listOf(text.toString())
        }

        val found = LinkedHashSet<String>()
        if (!hasNewline) {
            val cleaned = stripTimestampsAndUrls(text.toString().trim())
            if (cleaned.length >= 15 && !(cleaned.indexOf(':') != -1 && timestampOnlyRegex.matches(cleaned))) {
                extractNumericCodesFromLine(cleaned, found)
            }
            return if (found.isEmpty()) emptyList() else found.toList()
        }

        val multilineBuffer = StringBuilder(20)
        fun flushMultilineIfValid() {
            if (multilineBuffer.length in 15..16) {
                found.add(multilineBuffer.toString())
            }
            multilineBuffer.clear()
        }

        val str = text.toString()
        var start = 0
        val len = str.length
        while (start <= len) {
            val nl = str.indexOf('\n', start)
            val end = if (nl == -1) len else nl
            val trimmed = str.substring(start, end).trim()
            if (trimmed.isEmpty()) {
                flushMultilineIfValid()
            } else {
                val lineWithoutUrls = stripTimestampsAndUrls(trimmed)
                if (lineWithoutUrls.isEmpty() || (lineWithoutUrls.indexOf(':') != -1 && timestampOnlyRegex.matches(lineWithoutUrls))) {
                    flushMultilineIfValid()
                } else {
                    val beforeSize = found.size
                    if (countDigitsAtLeast(lineWithoutUrls, 15)) {
                        extractNumericCodesFromLine(lineWithoutUrls, found)
                    }
                    if (found.size > beforeSize) {
                        flushMultilineIfValid()
                    } else {
                        val strippedLine = stripNumericLinePrefixIfApplicable(lineWithoutUrls)
                        val lineDigits = digitsOnly(strippedLine)
                        if (lineDigits.isEmpty() || lineDigits.length > 16) {
                            flushMultilineIfValid()
                        } else {
                            multilineBuffer.append(lineDigits)
                            if (multilineBuffer.length in 15..16) {
                                flushMultilineIfValid()
                            } else if (multilineBuffer.length > 16) {
                                multilineBuffer.clear()
                                multilineBuffer.append(lineDigits)
                            }
                        }
                    }
                }
            }
            if (nl == -1) break
            start = nl + 1
        }

        flushMultilineIfValid()
        return if (found.isEmpty()) emptyList() else found.toList()
    }

    private fun extractNumericCodesFromLine(rawLine: String, results: MutableSet<String>) {
        // Fast path: pure digits
        if (isAllDigits(rawLine)) {
            if (rawLine.length in 15..16) results.add(rawLine)
            return
        }

        val lineNoPrefix = stripNumericLinePrefixIfApplicable(rawLine)
        val collapsedAll = digitsOnly(lineNoPrefix)
        val hasLower = containsLowercase(lineNoPrefix)
        val hasMultipleLongProseWords = hasLower &&
            proseWordRegex.findAll(lineNoPrefix).count { it.value.length >= 4 } >= 2

        if (!hasMultipleLongProseWords && isValidNumericCode(collapsedAll)) {
            results.add(collapsedAll)
            return
        }

        if (hasWhitespace(lineNoPrefix)) {
            val tokens = lineNoPrefix.split(whitespaceRegex)
            for (token in tokens) {
                if (token.length < 15) continue
                val stripped = stripNumericTokenPrefixIfApplicable(token)
                val d = digitsOnly(stripped)
                if (isValidNumericCode(d)) {
                    results.add(d)
                }
            }
        }

        if (containsLetter(lineNoPrefix)) {
            val segments = numericSeparatorBreakRegex.split(lineNoPrefix)
            for (seg in segments) {
                if (seg.length < 15) continue
                val cleanedSeg = digitsOnly(stripNumericLabelPrefix(seg))
                if (isValidNumericCode(cleanedSeg)) {
                    results.add(cleanedSeg)
                }
            }
        }
    }

    private fun stripNumericLinePrefixIfApplicable(line: String): String {
        if (line.length < 3 || line[0] !in '0'..'9') return line
        val match = linePrefixRegex.matchEntire(line) ?: return line
        val sep = match.groupValues[2]
        val rest = match.groupValues[3]
        val restDigits = digitsOnly(rest)
        if (isValidNumericCode(restDigits)) return rest

        val fullLen = countDigits(line)
        if ((sep == "." || sep == ")") && restDigits.isNotEmpty() && fullLen !in 15..16) {
            return rest
        }
        if (sep == "-" && line.substring(match.groupValues[1].length + 1).startsWith(" ") &&
            restDigits.isNotEmpty() && fullLen !in 15..16
        ) {
            return rest
        }
        return line
    }

    private fun stripNumericTokenPrefixIfApplicable(token: String): String {
        if (token.length < 17 || token[0] !in '0'..'9') return token
        val match = tokenPrefixRegex.matchEntire(token) ?: return token
        val rest = match.groupValues[3]
        return if (isValidNumericCode(digitsOnly(rest))) rest else token
    }

    private fun stripNumericLabelPrefix(segment: String): String {
        val trimmed = segment.trim()
        if (trimmed.isEmpty() || (trimmed.length <= 5 && standaloneLabelPrefixRegex.matches(trimmed))) return ""
        val rawDigits = digitsOnly(trimmed)
        if (isValidNumericCode(rawDigits)) return rawDigits
        if (trimmed[0] in '0'..'9') {
            val match = segmentLabelPrefixRegex.matchEntire(trimmed)
            if (match != null) {
                val restDigits = digitsOnly(match.groupValues[1])
                if (restDigits.isNotEmpty()) return restDigits
            }
        }
        return rawDigits
    }

    private fun digitsOnly(input: CharSequence): String {
        var nonDigits = false
        for (i in 0 until input.length) {
            if (input[i] !in '0'..'9') {
                nonDigits = true
                break
            }
        }
        if (!nonDigits) return input.toString()

        val sb = StringBuilder(input.length)
        for (i in 0 until input.length) {
            val ch = input[i]
            if (ch in '0'..'9') sb.append(ch)
        }
        return sb.toString()
    }

    fun isValidNumericCode(code: String): Boolean {
        if (code.length !in 15..16) return false
        return isAllDigits(code)
    }

    fun extractGarenaCodes(text: CharSequence?): List<String> {
        if (text.isNullOrBlank() || text.length < 12) return emptyList()

        var upperCount = 0
        var digitCount = 0
        var hasNewline = false
        for (i in 0 until text.length) {
            val ch = text[i]
            if (ch in 'A'..'Z') {
                upperCount++
            } else if (ch in '0'..'9') {
                digitCount++
            } else if (ch == '\n' || ch == '\r') {
                hasNewline = true
            }
        }
        if (upperCount == 0 || digitCount == 0 || upperCount + digitCount < 12) {
            return emptyList()
        }

        // Fast path: exact 12-char uppercase alphanumeric code
        if (text.length == 12 && upperCount + digitCount == 12) {
            return listOf(text.toString())
        }

        val found = LinkedHashSet<String>()
        if (!hasNewline) {
            val cleaned = stripTimestampsAndUrls(text.toString().trim())
            if (cleaned.length >= 12 && !(cleaned.indexOf(':') != -1 && timestampOnlyRegex.matches(cleaned))) {
                extractCompleteGarenaCodesFromLine(cleaned, found)
            }
            return if (found.isEmpty()) emptyList() else found.toList()
        }

        val multilineBuffer = StringBuilder(16)
        fun flushMultilineIfValid() {
            if (multilineBuffer.length == 12) {
                val candidate = multilineBuffer.toString()
                if (isValidGarenaCode(candidate)) {
                    found.add(candidate)
                }
            }
            multilineBuffer.clear()
        }

        val str = text.toString()
        var start = 0
        val len = str.length
        while (start <= len) {
            val nl = str.indexOf('\n', start)
            val end = if (nl == -1) len else nl
            val trimmed = str.substring(start, end).trim()
            if (trimmed.isEmpty()) {
                flushMultilineIfValid()
            } else {
                val lineWithoutUrls = stripTimestampsAndUrls(trimmed)
                if (lineWithoutUrls.isEmpty() || (lineWithoutUrls.indexOf(':') != -1 && timestampOnlyRegex.matches(lineWithoutUrls))) {
                    flushMultilineIfValid()
                } else {
                    val beforeSize = found.size
                    if (lineWithoutUrls.length >= 12) {
                        extractCompleteGarenaCodesFromLine(lineWithoutUrls, found)
                    }
                    if (found.size > beforeSize) {
                        flushMultilineIfValid()
                    } else {
                        val lineNoPrefix = stripLinePrefixIfApplicable(lineWithoutUrls)
                        val segments = if (containsLowercase(lineNoPrefix)) {
                            proseWordRegex.split(lineNoPrefix)
                        } else {
                            listOf(lineNoPrefix)
                        }
                        val chunkBuilder = StringBuilder(16)
                        for (seg in segments) {
                            val cleanedSeg = cleanGarenaSegment(seg)
                            if (cleanedSeg.isNotEmpty()) {
                                chunkBuilder.append(cleanedSeg)
                            }
                        }
                        if (chunkBuilder.isEmpty() || chunkBuilder.length > 12) {
                            flushMultilineIfValid()
                        } else {
                            multilineBuffer.append(chunkBuilder)
                            if (multilineBuffer.length == 12) {
                                flushMultilineIfValid()
                            } else if (multilineBuffer.length > 12) {
                                multilineBuffer.clear()
                                multilineBuffer.append(chunkBuilder)
                            }
                        }
                    }
                }
            }
            if (nl == -1) break
            start = nl + 1
        }

        flushMultilineIfValid()
        return if (found.isEmpty()) emptyList() else found.toList()
    }

    private fun extractCompleteGarenaCodesFromLine(line: String, results: MutableSet<String>) {
        // Fast path: clean 12-char code
        if (line.length == 12 && isValidGarenaCode(line)) {
            results.add(line)
            return
        }

        val lineWithoutPrefix = stripLinePrefixIfApplicable(line)
        if (hasWhitespace(lineWithoutPrefix)) {
            val tokens = lineWithoutPrefix.split(whitespaceRegex)
            for (token in tokens) {
                if (token.length < 12) continue
                val stripped = stripTokenPrefixIfApplicable(token)
                val cleaned = upperAlnumOnly(stripped)
                if (isValidGarenaCode(cleaned)) {
                    results.add(cleaned)
                }
            }
        } else {
            val stripped = stripTokenPrefixIfApplicable(lineWithoutPrefix)
            val cleaned = upperAlnumOnly(stripped)
            if (isValidGarenaCode(cleaned)) {
                results.add(cleaned)
                return
            }
        }

        val segments = if (containsLowercase(lineWithoutPrefix)) {
            proseWordRegex.split(lineWithoutPrefix)
        } else {
            listOf(lineWithoutPrefix)
        }
        for (seg in segments) {
            val trimmedSeg = seg.trim()
            if (trimmedSeg.length < 12) continue
            if (hasWhitespace(trimmedSeg) &&
                (suspectLabelDigitWhitespaceRegex.matches(trimmedSeg) ||
                    pureUpperWordPrefixWithSpaceDigitsRegex.containsMatchIn(trimmedSeg))
            ) {
                continue
            }
            val cleaned = cleanGarenaSegment(trimmedSeg)
            if (isValidGarenaCode(cleaned)) {
                results.add(cleaned)
            }
        }
    }

    private fun cleanGarenaSegment(segment: String): String {
        val trimmed = segment.trim()
        if (trimmed.isEmpty() || (trimmed.length <= 5 && standaloneLabelPrefixRegex.matches(trimmed))) return ""
        if (hasWhitespace(trimmed) && suspectLabelDigitWhitespaceRegex.matches(trimmed)) return ""
        val rawAlnum = upperAlnumOnly(trimmed)
        if (rawAlnum.length == 12 && isValidGarenaCode(rawAlnum)) {
            return rawAlnum
        }
        if (trimmed[0] in '0'..'9') {
            val match = segmentLabelPrefixRegex.matchEntire(trimmed)
            if (match != null) {
                val restAlnum = upperAlnumOnly(match.groupValues[1])
                if (restAlnum.isNotEmpty()) {
                    return restAlnum
                }
            }
        }
        return rawAlnum
    }

    private fun stripLinePrefixIfApplicable(line: String): String {
        if (line.length < 3 || line[0] !in '0'..'9') return line
        val match = linePrefixRegex.matchEntire(line) ?: return line
        val sep = match.groupValues[2]
        val rest = match.groupValues[3]
        val restCleaned = upperAlnumOnly(rest)
        if (isValidGarenaCode(restCleaned)) return rest

        val fullLen = countUpperAlnum(line)
        if ((sep == "." || sep == ")") && restCleaned.isNotEmpty() && fullLen != 12) {
            return rest
        }
        if (sep == "-" && line.substring(match.groupValues[1].length + 1).startsWith(" ") &&
            restCleaned.isNotEmpty() && fullLen != 12
        ) {
            return rest
        }
        return line
    }

    private fun stripTokenPrefixIfApplicable(token: String): String {
        if (token.length < 14 || token[0] !in '0'..'9') return token
        val match = tokenPrefixRegex.matchEntire(token) ?: return token
        val rest = match.groupValues[3]
        val restCleaned = upperAlnumOnly(rest)
        return if (isValidGarenaCode(restCleaned)) rest else token
    }

    private fun upperAlnumOnly(input: CharSequence): String {
        var needsStrip = false
        for (i in 0 until input.length) {
            val ch = input[i]
            if (ch !in 'A'..'Z' && ch !in '0'..'9') {
                needsStrip = true
                break
            }
        }
        if (!needsStrip) return input.toString()

        val sb = StringBuilder(input.length)
        for (i in 0 until input.length) {
            val ch = input[i]
            if (ch in 'A'..'Z' || ch in '0'..'9') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun isValidGarenaCode(code: String): Boolean {
        if (code.length != 12) return false
        var hasUpper = false
        var hasDigit = false
        for (i in 0 until code.length) {
            val ch = code[i]
            when (ch) {
                in 'A'..'Z' -> hasUpper = true
                in '0'..'9' -> hasDigit = true
                else -> return false
            }
        }
        return hasUpper && hasDigit
    }

    private fun isAllDigits(cs: CharSequence): Boolean {
        for (i in 0 until cs.length) {
            if (cs[i] !in '0'..'9') return false
        }
        return true
    }

    private fun countDigits(cs: CharSequence): Int {
        var n = 0
        for (i in 0 until cs.length) if (cs[i] in '0'..'9') n++
        return n
    }

    private fun countDigitsAtLeast(cs: CharSequence, min: Int): Boolean {
        var n = 0
        for (i in 0 until cs.length) {
            if (cs[i] in '0'..'9') {
                n++
                if (n >= min) return true
            }
        }
        return false
    }

    private fun countUpperAlnum(cs: CharSequence): Int {
        var n = 0
        for (i in 0 until cs.length) {
            val ch = cs[i]
            if (ch in 'A'..'Z' || ch in '0'..'9') n++
        }
        return n
    }

    private fun containsLowercase(cs: CharSequence): Boolean {
        for (i in 0 until cs.length) {
            if (cs[i] in 'a'..'z') return true
        }
        return false
    }

    private fun containsLetter(cs: CharSequence): Boolean {
        for (i in 0 until cs.length) {
            val ch = cs[i]
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch.isLetter()) return true
        }
        return false
    }

    private fun hasWhitespace(cs: CharSequence): Boolean {
        for (i in 0 until cs.length) {
            if (cs[i].isWhitespace()) return true
        }
        return false
    }

    fun formatForDisplay(code: String): String {
        return code.chunked(4).joinToString(" ")
    }
}
