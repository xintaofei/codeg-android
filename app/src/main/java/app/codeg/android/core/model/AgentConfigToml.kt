package app.codeg.android.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Codex's config lives in `~/.codex/config.toml` (structured toggles) +
 * `~/.codex/auth.json` (the API key). This is a line-based TOML editor ported 1:1
 * from the iOS `AgentConfigTOML.swift` (which mirrors the web `acp-agent-settings.tsx`).
 * Faithful enough to preserve unknown keys/sections; anything exotic is preserved
 * verbatim and editable via the native-config (raw TOML) editor.
 */
object AgentToml {

    private val lenientJson = Json { isLenient = true; ignoreUnknownKeys = true }

    // region Line split / join

    private fun lines(text: String): List<String> = text.replace("\r\n", "\n").split("\n")

    private fun join(lines: List<String>): String = lines.joinToString("\n").trim()

    /** A UTF-8 byte order mark as it decodes: not whitespace, so `trim()` keeps it — and on the
     *  first line it would hide that line's key or header from every scan. */
    private const val BOM = "\uFEFF"

    /** [text] without a leading byte order mark, for reading. */
    private fun withoutBom(text: String): String = text.removePrefix(BOM)

    /** [edit] applied to [text] past a leading byte order mark, which the result keeps. */
    private inline fun keepingBom(text: String, edit: (String) -> String): String {
        if (!text.startsWith(BOM)) return edit(text)
        val out = edit(text.removePrefix(BOM))
        return if (out.isEmpty()) out else BOM + out
    }

    /**
     * [edit] applied to [text], unless the text has a value left open at its end
     * ([hasUnterminatedValue]): then [text] comes back unchanged. Such a value's span runs to
     * the end of the file, so a structured edit there would replace (or delete) everything below
     * it — a TOML file in that state is refused until the raw editor fixes it.
     */
    private inline fun structuredEdit(text: String, edit: (String) -> String): String =
        if (hasUnterminatedValue(text)) text else keepingBom(text, edit)

    // endregion

    // region Tiny regex helpers

    private fun capture(pattern: String, s: String): String? =
        Regex(pattern).find(s)?.groupValues?.getOrNull(1)

    private fun matchesRe(pattern: String, s: String): Boolean = Regex(pattern).containsMatchIn(s)

    /** Minimal JSON string quoting for TOML values (matches `JSON.stringify(str)`). */
    fun jsonQuote(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        return sb.append("\"").toString()
    }

    // endregion

    // region TOML scalar parsing

    // A small TOML tokenizer for keys and string values, so every reader and writer agrees on
    // what a line names: a dotted key is segments — bare (`A-Za-z0-9_-`), "basic" (with
    // escapes) or 'literal' — with whitespace allowed around the dots, and
    // `[model_providers."mine"]` is the same table as `[model_providers.mine]`.

    private fun isBareKeyChar(c: Char): Boolean = (c.isLetterOrDigit() && c.code < 128) || c == '_' || c == '-'

    /** A basic escape at [text]`[i]` (just past the backslash): its text and the index after. */
    private fun readEscape(text: String, i: Int): Pair<String, Int>? {
        if (i >= text.length) return null
        return when (text[i]) {
            'b' -> "\b" to i + 1
            't' -> "\t" to i + 1
            'n' -> "\n" to i + 1
            'f' -> "\u000C" to i + 1
            'r' -> "\r" to i + 1
            'e' -> "\u001B" to i + 1
            '"' -> "\"" to i + 1
            '\\' -> "\\" to i + 1
            'u', 'U' -> {
                val len = if (text[i] == 'u') 4 else 8
                val hex = text.substring(i + 1, minOf(text.length, i + 1 + len))
                if (hex.length != len) return null
                val code = hex.toIntOrNull(16)?.takeIf { Character.isValidCodePoint(it) } ?: return null
                String(Character.toChars(code)) to i + 1 + len
            }
            else -> null
        }
    }

    /** A single-line "basic" string at [text]`[i]` (the opening quote): its value and the index
     *  after the closing quote. */
    private fun readBasicString(text: String, i: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var j = i + 1
        while (j < text.length) {
            val c = text[j]
            when {
                c == '"' -> return sb.toString() to j + 1
                c == '\n' -> return null
                c == '\\' -> {
                    val (t, next) = readEscape(text, j + 1) ?: return null
                    sb.append(t)
                    j = next
                }
                else -> { sb.append(c); j++ }
            }
        }
        return null
    }

    /**
     * A string value at [text]`[i]` in any of TOML's four forms — basic, literal, multi-line
     * basic (a newline right after the opening delimiter is dropped, a line-ending backslash
     * joins lines) and multi-line literal — with the index after it; null for no string.
     */
    internal fun readStringValue(text: String, i: Int): Pair<String, Int>? {
        if (i >= text.length) return null
        fun skipOpeningNewline(j: Int): Int = when {
            text.startsWith("\r\n", j) -> j + 2
            text.startsWith("\n", j) -> j + 1
            else -> j
        }
        // The closing run's length (3 to 5: up to two quotes may sit just inside it), 0 if none.
        fun closing(j: Int, quote: Char): Int {
            var n = 0
            while (j + n < text.length && text[j + n] == quote && n < 5) n++
            return if (n >= 3) n else 0
        }
        val tripleBasic = "\"\"\""
        val tripleLiteral = "'''"
        if (text.startsWith(tripleBasic, i)) {
            val sb = StringBuilder()
            var j = skipOpeningNewline(i + 3)
            while (j < text.length) {
                val run = if (text[j] == '"') closing(j, '"') else 0
                if (run > 0) {
                    repeat(run - 3) { sb.append('"') }
                    return sb.toString() to j + run
                }
                if (text[j] == '\\') {
                    var k = j + 1
                    while (k < text.length && (text[k] == ' ' || text[k] == '\t')) k++
                    if (k < text.length && (text[k] == '\n' || text[k] == '\r')) {
                        // A line-ending backslash: the newline and the whitespace after it go.
                        while (k < text.length && text[k].isWhitespace()) k++
                        j = k
                        continue
                    }
                    val (t, next) = readEscape(text, j + 1) ?: return null
                    sb.append(t)
                    j = next
                    continue
                }
                sb.append(text[j])
                j++
            }
            return null
        }
        if (text.startsWith(tripleLiteral, i)) {
            val from = skipOpeningNewline(i + 3)
            var j = from
            while (j < text.length) {
                val run = if (text[j] == '\'') closing(j, '\'') else 0
                if (run > 0) return text.substring(from, j) + "'".repeat(run - 3) to j + run
                j++
            }
            return null
        }
        if (text[i] == '"') return readBasicString(text, i)
        if (text[i] == '\'') {
            val end = text.indexOf('\'', i + 1)
            val nl = text.indexOf('\n', i + 1)
            if (end < 0 || nl in 0 until end) return null
            return text.substring(i + 1, end) to end + 1
        }
        return null
    }

    /** A dotted key at [text]`[from]`: its segments and the index after it (whitespace past the
     *  last segment skipped). Null when no key starts there. */
    internal fun readKeyPath(text: String, from: Int): Pair<List<String>, Int>? {
        val segments = mutableListOf<String>()
        var i = from
        fun skipWs() { while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++ }
        while (true) {
            skipWs()
            if (i >= text.length) return null
            val c = text[i]
            when {
                c == '"' -> {
                    val (v, next) = readBasicString(text, i) ?: return null
                    segments += v
                    i = next
                }
                c == '\'' -> {
                    val end = text.indexOf('\'', i + 1).takeIf { it > i } ?: return null
                    segments += text.substring(i + 1, end)
                    i = end + 1
                }
                isBareKeyChar(c) -> {
                    val st = i
                    while (i < text.length && isBareKeyChar(text[i])) i++
                    segments += text.substring(st, i)
                }
                else -> return null
            }
            skipWs()
            if (i < text.length && text[i] == '.') { i++; continue }
            return segments to i
        }
    }

    /** A line's `key = value` key path, and where its value starts in the TRIMMED line. */
    private fun assignmentAt(rawLine: String): Pair<List<String>, Int>? {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("[")) return null
        val (path, end) = readKeyPath(line, 0) ?: return null
        if (end >= line.length || line[end] != '=') return null
        return path to end + 1
    }

    /** A line's assignment key path, or null. */
    internal fun assignmentPath(rawLine: String): List<String>? = assignmentAt(rawLine)?.first

    /** Whether [rawLine] assigns [key] (a bare dotted key: `base_url`, `features.skills`). */
    private fun assigns(rawLine: String, key: String): Boolean = assignmentPath(rawLine) == key.split('.')

    /** A key segment as a header or key writes it: bare when it can be, else quoted. */
    private fun keySegment(segment: String): String =
        if (segment.isNotEmpty() && segment.all(::isBareKeyChar)) segment else jsonQuote(segment)

    /**
     * The string assigned on line [index] of [lines] — in any form, a multi-line one read to
     * its closing delimiter on a later line — with its key path; null when it assigns no string.
     */
    private fun stringAssignmentAt(lines: List<String>, index: Int): Pair<List<String>, String>? {
        val raw = lines[index]
        val (path, valueStart) = assignmentAt(raw) ?: return null
        val trimmed = raw.trim()
        var i = valueStart
        while (i < trimmed.length && (trimmed[i] == ' ' || trimmed[i] == '\t')) i++
        val text = (listOf(trimmed) + lines.subList(index + 1, lines.size)).joinToString("\n")
        val (value, _) = readStringValue(text, i) ?: return null
        return path to value
    }

    private fun booleanAssignment(rawLine: String): Pair<List<String>, Boolean>? {
        val (path, valueStart) = assignmentAt(rawLine) ?: return null
        val valueText = rawLine.trim().substring(valueStart).trim()
        if (matchesRe("^(true|false)(?:\\s+#.*)?$", valueText)) return path to valueText.startsWith("true")
        return null
    }

    private fun parseBooleanAssignment(rawLine: String): Pair<String, Boolean>? =
        booleanAssignment(rawLine)?.let { (path, value) -> path.joinToString(".") to value }

    // endregion

    // region Extract (read)

    data class CodexTomlValues(
        val model: String = "",
        val modelProvider: String = "",
        val modelReasoningEffort: CodexReasoningEffort = CodexReasoningEffort.FALLBACK,
        val providerNames: List<String> = emptyList(),
        val providerBaseUrls: Map<String, String> = emptyMap(),
        val providerSupportsWebsockets: Map<String, Boolean> = emptyMap(),
        val featureResponsesWebsocketsV2: Boolean = false,
        val featureSkills: Boolean = false,
        val serviceTierFast: Boolean = false,
    )

    fun extractCodexToml(configTomlText: String): CodexTomlValues {
        var model = ""
        var modelProvider = ""
        var reasoning = CodexReasoningEffort.FALLBACK
        val providerBaseUrls = LinkedHashMap<String, String>()
        val providerSupportsWs = LinkedHashMap<String, Boolean>()
        var featureWsV2 = false
        var featureSkills = false
        var serviceTierFast = false
        val providerNames = LinkedHashSet<String>()
        // Every key is resolved to its ABSOLUTE path — the header it sits under plus its own
        // dotted path — so `[features]` + `skills`, root `features.skills` and
        // `features."skills"` are one key, as are `[model_providers.x]` + `base_url`,
        // `[model_providers]` + `x.base_url` and root `model_providers.x.base_url`. A root key
        // (`model`) is only the root's: the same key under `[profiles.<name>]` is that profile's
        // (the desktop's fix, ported). Keys under an `[[array]]` header match nothing here.
        var header: List<String>? = emptyList()

        val all = lines(withoutBom(configTomlText))
        val inString = linesInsideMultilineString(all)
        for ((index, rawLine) in all.withIndex()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || inString[index]) continue
            if (isSectionHeader(rawLine)) {
                // The table a header opens, by key segments (`[model_providers."mine"] # x`
                // included); an array header, or one this reader cannot read, opens nothing.
                header = sectionPath(rawLine)
                header?.let { h -> if (h.size == 2 && h[0] == "model_providers") providerNames.add(h[1].trim()) }
                continue
            }
            val base = header ?: continue
            val path = assignmentPath(rawLine)?.let { base + it } ?: continue
            if (path.size >= 2 && path[0] == "model_providers") providerNames.add(path[1].trim())
            val providerKey = if (path.size == 3 && path[0] == "model_providers") path[1] to path[2] else null
            // A string in any form, a multi-line one read to its end.
            val string = stringAssignmentAt(all, index)?.second?.trim()
            if (string != null) {
                when {
                    path == listOf("model") -> model = string
                    path == listOf("model_provider") -> modelProvider = string
                    path == listOf("model_reasoning_effort") -> reasoning = CodexReasoningEffort.fromWire(string)
                    path == listOf("service_tier") -> serviceTierFast = string.lowercase() == "fast"
                    providerKey?.second == "base_url" && string.isNotEmpty() -> providerBaseUrls[providerKey.first] = string
                }
                continue
            }
            val boolean = booleanAssignment(rawLine)?.second ?: continue
            when {
                providerKey?.second == "supports_websockets" -> providerSupportsWs[providerKey.first] = boolean
                path == listOf("features", "responses_websockets_v2") -> featureWsV2 = boolean
                path == listOf("features", "skills") -> featureSkills = boolean
            }
        }

        if (modelProvider.trim().isNotEmpty()) providerNames.add(modelProvider.trim())
        providerNames.add(CODEX_DEFAULT_MODEL_PROVIDER)
        for (name in providerBaseUrls.keys) if (name.trim().isNotEmpty()) providerNames.add(name.trim())

        return CodexTomlValues(
            model = model,
            modelProvider = modelProvider,
            modelReasoningEffort = reasoning,
            providerNames = providerNames.toList(),
            providerBaseUrls = providerBaseUrls,
            providerSupportsWebsockets = providerSupportsWs,
            featureResponsesWebsocketsV2 = featureWsV2,
            featureSkills = featureSkills,
            serviceTierFast = serviceTierFast,
        )
    }

    data class CodexValues(
        val apiBaseUrl: String = "",
        val apiKey: String? = "",
        val model: String = "",
        val modelProvider: String = "",
        val reasoningEffort: CodexReasoningEffort = CodexReasoningEffort.FALLBACK,
        val supportsWebsockets: Boolean = false,
        val skills: Boolean = false,
        val serviceTierFast: Boolean = false,
    )

    fun extractCodex(authJsonText: String, configTomlText: String): CodexValues {
        val auth = parseAuthObject(authJsonText)
        val toml = extractCodexToml(configTomlText)
        val hasExplicit = toml.modelProvider.trim().isNotEmpty()
        val active = if (hasExplicit) toml.modelProvider.trim() else CODEX_DEFAULT_MODEL_PROVIDER
        val baseUrl = if (hasExplicit) {
            toml.providerBaseUrls[active] ?: ""
        } else {
            toml.providerBaseUrls[CODEX_DEFAULT_MODEL_PROVIDER] ?: toml.providerBaseUrls["openai"] ?: ""
        }
        val websockets = toml.providerSupportsWebsockets[active]
            ?: if (active == CODEX_DEFAULT_MODEL_PROVIDER) toml.featureResponsesWebsocketsV2 else false
        val apiKey: String? = if (auth.error == null && auth.obj != null) {
            JsonConfig.pickFirstString(auth.obj, listOf("OPENAI_API_KEY", "OPENAI_API_TOKEN", "API_KEY")) ?: ""
        } else {
            null
        }
        return CodexValues(
            apiBaseUrl = baseUrl,
            apiKey = apiKey,
            model = toml.model,
            modelProvider = active,
            reasoningEffort = toml.modelReasoningEffort,
            supportsWebsockets = websockets,
            skills = toml.featureSkills,
            serviceTierFast = toml.serviceTierFast,
        )
    }

    // endregion

    // region auth.json

    private data class AuthParsed(val obj: Map<String, JsonElement>?, val error: String?)

    private fun parseAuthObject(text: String): AuthParsed {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return AuthParsed(emptyMap(), null)
        val p = JsonConfig.parse(trimmed)
        return if (p.error != null) AuthParsed(null, p.error) else AuthParsed(p.config, null)
    }

    fun inferCodexAuthMode(authJsonText: String): CodexAuthMode {
        val obj = parseAuthObject(authJsonText).obj
        if (obj != null) {
            val authMode = obj["auth_mode"]?.asStringOrNull()
            val hasKey = obj.containsKey("OPENAI_API_KEY") && obj["OPENAI_API_KEY"] != JsonNull
            if (authMode == "chatgpt" || !hasKey) return CodexAuthMode.CHATGPT_SUBSCRIPTION
        }
        return CodexAuthMode.API_KEY
    }

    /**
     * Set/clear the OPENAI_API_KEY in auth.json (api_key mode only; never touches
     * `auth_mode`/`tokens`, so a chatgpt-subscription agent is left intact).
     */
    fun patchCodexAuth(authJsonText: String, apiKey: String): String {
        val parsed = parseAuthObject(authJsonText)
        val obj = LinkedHashMap<String, JsonElement>(if (parsed.error == null) parsed.obj ?: emptyMap() else emptyMap())
        val key = apiKey.trim()
        if (key.isNotEmpty()) {
            obj["OPENAI_API_KEY"] = JsonPrimitive(key)
            obj.remove("API_KEY")
        } else {
            obj.remove("OPENAI_API_KEY")
            obj.remove("OPENAI_API_TOKEN")
            obj.remove("API_KEY")
        }
        return JsonConfig.serialize(obj)
    }

    // endregion

    // region TOML root writers

    /**
     * Whether a line opens a new table — `[table]` or `[[array]]` — allowing the trailing comment
     * TOML permits after a header (the desktop's `isTomlSectionHeader`). Matching `[x]` exactly
     * made `[profiles.work] # local` invisible, so the lines below it read as root keys and a
     * root write landed inside the profile.
     */
    internal fun isSectionHeader(rawLine: String): Boolean {
        val line = rawLine.trim()
        return line.startsWith("[") && (headerAt(rawLine) != null || matchesRe("^\\[.*\\]\\s*(?:#.*)?$", line))
    }

    /** A header's key path and whether it is an `[[array]]` one, when the line is a header the
     *  tokenizer reads: `[` path `]` (or `[[` path `]]`), then only a comment. */
    private fun headerAt(rawLine: String): Pair<List<String>, Boolean>? {
        val line = rawLine.trim()
        if (!line.startsWith("[")) return null
        val array = line.startsWith("[[")
        val (path, end) = readKeyPath(line, if (array) 2 else 1) ?: return null
        val close = if (array) "]]" else "]"
        if (!line.startsWith(close, end)) return null
        val rest = line.substring(end + close.length).trim()
        if (rest.isNotEmpty() && !rest.startsWith("#")) return null
        return path to array
    }

    /** The table a `[table]` header opens, as key segments (`[ a . "b.c" ] # x` is
     *  `[a, b.c]`); null for anything else, an `[[array]]` header included. */
    internal fun sectionPath(rawLine: String): List<String>? = headerAt(rawLine)?.takeIf { !it.second }?.first

    /** The lines of table [name]: its header's index and the index of the next header (or the
     *  end), by the same comment- and multi-line-string-aware scan as the root table. */
    private fun tableRange(lines: List<String>, path: List<String>): Pair<Int, Int>? {
        val inString = linesInsideMultilineString(lines)
        var start = -1
        for ((i, l) in lines.withIndex()) {
            if (inString[i]) continue
            if (start < 0) {
                if (sectionPath(l) == path) start = i
                continue
            }
            if (isSectionHeader(l)) return start to i
        }
        return if (start < 0) null else start to lines.size
    }

    /**
     * For each line, whether it begins inside a value opened on an earlier line — a multi-line
     * string (`\"\"\"` / `\'\'\'`) or an array or inline table spanning lines (nested ones, and
     * strings and comments inside them, included) — and so is part of that value, not structure:
     * `  ["a", "b"]` inside an array is no header, `x = 1` inside a string no key. Every scanner
     * skips such lines, and a value's span runs on through them (an insertion after a key goes
     * past its whole value). The desktop's `tomlLinesInsideMultilineString`, extended to arrays.
     */
    internal fun linesInsideMultilineString(lines: List<String>): BooleanArray = scanValues(lines).inside

    /**
     * Whether [tomlText] ends inside a value — a multi-line string never closed, or an array or
     * inline table never closed (`model = [` typed into the raw editor). Every value's span then
     * runs to the end of the file, so the structured writers refuse to touch such a text (they
     * return it unchanged) and the panel locks its structured fields until it is fixed.
     */
    fun hasUnterminatedValue(tomlText: String): Boolean = scanValues(lines(withoutBom(tomlText))).openAtEnd

    /** [linesInsideMultilineString]'s lines, and whether a value is still open after the last. */
    private class ValueScan(val inside: BooleanArray, val openAtEnd: Boolean)

    private fun scanValues(lines: List<String>): ValueScan {
        val inside = BooleanArray(lines.size)
        var open: String? = null
        // Open `[` / `{` of a value (never of a header line).
        var depth = 0
        for ((index, line) in lines.withIndex()) {
            inside[index] = open != null || depth > 0
            // A header at the top level: its brackets are no value's.
            if (open == null && depth == 0 && isSectionHeader(line)) continue
            var i = 0
            while (i < line.length) {
                val o = open
                if (o != null) {
                    if (o == "\"\"\"" && line[i] == '\\') { i += 2; continue }
                    if (line.startsWith(o, i)) {
                        var end = i + 3
                        var extra = 0
                        while (extra < 2 && end < line.length && line[end] == o[0]) { end += 1; extra += 1 }
                        i = end
                        open = null
                        continue
                    }
                    i += 1
                    continue
                }
                val ch = line[i]
                if (ch == '#') break
                if (line.startsWith("\"\"\"", i) || line.startsWith("'''", i)) {
                    open = if (ch == '"') "\"\"\"" else "'''"
                    i += 3
                    continue
                }
                if (ch == '"') {
                    i += 1
                    while (i < line.length && line[i] != '"') i += if (line[i] == '\\') 2 else 1
                    i += 1
                    continue
                }
                if (ch == '\'') {
                    val end = line.indexOf('\'', i + 1)
                    i = if (end < 0) line.length else end + 1
                    continue
                }
                if (ch == '[' || ch == '{') depth += 1
                else if ((ch == ']' || ch == '}') && depth > 0) depth -= 1
                i += 1
            }
        }
        return ValueScan(inside, open != null || depth > 0)
    }

    private fun rootEndIndex(lines: List<String>): Int {
        val inString = linesInsideMultilineString(lines)
        for ((i, l) in lines.withIndex()) {
            if (!inString[i] && isSectionHeader(l)) return i
        }
        return lines.size
    }

    private fun rootAssignmentIndex(lines: List<String>, key: String): Int {
        val end = rootEndIndex(lines)
        val inString = linesInsideMultilineString(lines)
        for (i in 0 until end) if (!inString[i] && assigns(lines[i], key)) return i
        return -1
    }

    /** The first line in `[from, until)` assigning [key] — never a line of a multi-line
     *  string's content (`base_url = …` written inside a `"""` value is text, not a key). */
    private fun assignmentIndex(lines: List<String>, from: Int, until: Int, key: String): Int {
        val inString = linesInsideMultilineString(lines)
        for (i in from until until) if (!inString[i] && assigns(lines[i], key)) return i
        return -1
    }

    /**
     * Replace (or, with [lineText] null, delete) the assignment starting at [idx] together with
     * the rest of its value: a multi-line string opened on that line runs on to its closing
     * delimiter, and leaving those lines behind — or deleting a line that holds the closer —
     * would leave an unterminated string.
     */
    private fun replaceAssignment(lines: MutableList<String>, idx: Int, lineText: String?) {
        val inString = linesInsideMultilineString(lines)
        var end = idx + 1
        while (end < lines.size && inString[end]) end++
        repeat(end - idx) { lines.removeAt(idx) }
        if (lineText != null) lines.add(idx, lineText)
    }

    private fun preferredRootInsertion(lines: List<String>, key: String): Int {
        if (key == "model") {
            val p = rootAssignmentIndex(lines, "model_provider")
            return if (p >= 0) p else 0
        }
        if (key == "model_reasoning_effort") {
            val m = rootAssignmentIndex(lines, "model")
            return if (m >= 0) m + 1 else 0
        }
        var insertAt = rootEndIndex(lines)
        while (insertAt > 0 && lines[insertAt - 1].trim().isEmpty()) insertAt--
        return insertAt
    }

    fun setRootString(tomlText: String, key: String, value: String): String =
        structuredEdit(tomlText) { setRootStringIn(it, key, value) }

    private fun setRootStringIn(tomlText: String, key: String, value: String): String {
        val ls = lines(tomlText).toMutableList()
        val idx = rootAssignmentIndex(ls, key)
        val next = value.trim()
        if (next.isEmpty()) {
            if (idx >= 0) replaceAssignment(ls, idx, null)
            return join(ls)
        }
        val lineText = "$key = ${jsonQuote(value)}"
        if (idx >= 0) replaceAssignment(ls, idx, lineText)
        else ls.add(maxOf(0, preferredRootInsertion(ls, key)), lineText)
        return join(ls)
    }

    /**
     * Set root-table boolean [key] — or, for a null [value], delete its line (a key whose
     * default is false is switched off by removing it, never by writing `= false`). A new key
     * goes at the top of the root table, before the first `[section]`; a same-named key inside a
     * section is not the root's and is never touched. Like every writer here the text comes back
     * with LF line endings and no surrounding blank lines (a documented difference from the
     * desktop, which keeps CRLF).
     */
    fun setRootBool(tomlText: String, key: String, value: Boolean?): String =
        structuredEdit(tomlText) { setRootBoolIn(it, key, value) }

    private fun setRootBoolIn(tomlText: String, key: String, value: Boolean?): String {
        val ls = lines(tomlText).toMutableList()
        val idx = rootAssignmentIndex(ls, key)
        if (value == null) {
            if (idx >= 0) replaceAssignment(ls, idx, null)
            return join(ls)
        }
        val lineText = "$key = ${if (value) "true" else "false"}"
        if (idx >= 0) replaceAssignment(ls, idx, lineText) else ls.add(0, lineText)
        return join(ls)
    }

    /**
     * Set (or, for null, delete) root boolean [key] changing only that one line — the desktop's
     * `updateTomlRootBooleanKey`: every other line, blank lines, the trailing newline and the
     * line endings (CRLF stays CRLF) are kept as they were. A new key goes at the end of the root
     * table (before the first `[section]`, past its trailing blank lines).
     */
    fun patchRootBoolLine(tomlText: String, key: String, value: Boolean?): String =
        structuredEdit(tomlText) { patchRootBoolLineIn(it, key, value) }

    private fun patchRootBoolLineIn(tomlText: String, key: String, value: Boolean?): String {
        val eol = if ("\r\n" in tomlText) "\r\n" else "\n"
        val ls = tomlText.split(Regex("\r?\n")).toMutableList()
        val idx = rootAssignmentIndex(ls, key)
        if (value == null) {
            if (idx >= 0) replaceAssignment(ls, idx, null)
            return ls.joinToString(eol)
        }
        val lineText = "$key = ${if (value) "true" else "false"}"
        if (idx >= 0) {
            if (parseBooleanAssignment(ls[idx])?.second == value) return tomlText
            replaceAssignment(ls, idx, lineText)
        } else {
            var insertAt = rootEndIndex(ls)
            while (insertAt > 0 && ls[insertAt - 1].trim().isEmpty()) insertAt--
            ls.add(insertAt, lineText)
        }
        if (tomlText.isEmpty()) return lineText + eol
        return ls.joinToString(eol)
    }

    /** Codex's root `suppress_unstable_features_warning` (server ≥ 0.49.0): silences the
     *  "Under-development features enabled" notice codex prints on connect. */
    const val CODEX_SUPPRESS_UNSTABLE_WARNING_KEY = "suppress_unstable_features_warning"

    /** Whether the root table sets it to `true` (one under a `[section]` is not it). */
    fun codexSuppressUnstableWarning(tomlText: String): Boolean {
        val ls = lines(withoutBom(tomlText))
        val idx = rootAssignmentIndex(ls, CODEX_SUPPRESS_UNSTABLE_WARNING_KEY)
        return idx >= 0 && parseBooleanAssignment(ls[idx])?.second == true
    }

    /** On writes `= true`; off deletes the line (upstream's default is false) — never `= false`,
     *  and no other line's content changes. Not part of [patchCodex], which re-serializes the root
     *  `model` on every call. */
    fun patchCodexSuppressUnstableWarning(tomlText: String, on: Boolean): String =
        setRootBool(tomlText, CODEX_SUPPRESS_UNSTABLE_WARNING_KEY, if (on) true else null)

    // endregion

    // region TOML section writers

    private fun sectionRange(lines: List<String>, name: String): Pair<Int, Int>? = tableRange(lines, name.split('.'))

    /** An assignment with its line, the header it sits under, and its ABSOLUTE key path. */
    private class AbsoluteAssignment(val index: Int, val header: List<String>, val path: List<String>)

    /** Every assignment in [lines] with its absolute path (none under an `[[array]]` header, nor
     *  inside a multi-line string). */
    private fun absoluteAssignments(lines: List<String>): List<AbsoluteAssignment> {
        val inString = linesInsideMultilineString(lines)
        var header: List<String>? = emptyList()
        val out = mutableListOf<AbsoluteAssignment>()
        for ((i, l) in lines.withIndex()) {
            if (inString[i]) continue
            if (isSectionHeader(l)) { header = sectionPath(l); continue }
            val h = header ?: continue
            assignmentPath(l)?.let { out += AbsoluteAssignment(i, h, h + it) }
        }
        return out
    }

    private fun keyText(segments: List<String>): String = segments.joinToString(".") { keySegment(it) }

    /**
     * Set (or, with [valueText] null, delete) [table]`.`[key] when the table has no `[table]`
     * header of its own but is defined otherwise — by dotted keys at the root
     * (`features.skills = true`) or under a parent (`[model_providers]` + `x.base_url`): a
     * `[table]` header then would redeclare it, which TOML (and codex) reject. The key is updated
     * where it is, or added beside the table's other dotted keys, in the same spelling's form.
     * Returns false — the caller's own table logic applies — when the table has its own header,
     * or is not defined at all.
     */
    private fun upsertOutsideHeader(ls: MutableList<String>, table: List<String>, key: String, valueText: String?): Boolean {
        if (tableRange(ls, table) != null) return false
        val full = table + key.split('.')
        val all = absoluteAssignments(ls)
        all.firstOrNull { it.path == full }?.let { a ->
            replaceAssignment(ls, a.index, valueText?.let { "${keyText(full.drop(a.header.size))} = $it" })
            return true
        }
        // Only a dotted key written in the table's own scope — under the root or an ancestor
        // header (`model_providers.mine.base_url` at the root, `mine.base_url` under
        // `[model_providers]`) — defines it and takes the new key beside it. A key under a child
        // header (`[model_providers.mine.http_headers]`) does not: the table is then defined by
        // headers only, and its own `[table]` header is still the valid way to add to it.
        val anchor = all.lastOrNull { a ->
            a.header.size < table.size && table.take(a.header.size) == a.header &&
                a.path.size > table.size && a.path.take(table.size) == table
        } ?: return false
        if (valueText != null) {
            val inString = linesInsideMultilineString(ls)
            var after = anchor.index + 1
            while (after < ls.size && inString[after]) after++
            ls.add(after, "${keyText(full.drop(anchor.header.size))} = $valueText")
        }
        return true
    }

    /**
     * `upsertTomlSectionBooleanKey` ([value]==null deletes the key, pruning the
     * section if it becomes empty).
     */
    fun upsertSectionBool(tomlText: String, name: String, key: String, value: Boolean?): String =
        structuredEdit(tomlText) { upsertSectionBoolIn(it, name, key, value) }

    private fun upsertSectionBoolIn(tomlText: String, name: String, key: String, value: Boolean?): String {
        val ls = lines(tomlText).toMutableList()
        if (upsertOutsideHeader(ls, name.split('.'), key, value?.let { if (it) "true" else "false" })) return join(ls)
        val sec = sectionRange(ls, name)
        if (sec != null) {
            val (start, end) = sec
            val assignIdx = assignmentIndex(ls, start + 1, end, key)
            if (value == null) {
                if (assignIdx >= 0) replaceAssignment(ls, assignIdx, null)
                val refreshed = sectionRange(ls, name)
                if (refreshed != null) {
                    val (rStart, rEnd) = refreshed
                    val hasEntries = (rStart + 1 until rEnd).any { idx ->
                        val l = ls[idx].trim()
                        l.isNotEmpty() && !l.startsWith("#")
                    }
                    if (!hasEntries) {
                        val before = ls.subList(0, rStart).toMutableList()
                        val after = ls.subList(rEnd, ls.size).toMutableList()
                        while (before.isNotEmpty() && before.last().trim().isEmpty()) before.removeAt(before.size - 1)
                        while (after.isNotEmpty() && after.first().trim().isEmpty()) after.removeAt(0)
                        val merged = if (before.isNotEmpty() && after.isNotEmpty()) before + listOf("") + after else before + after
                        return join(merged)
                    }
                }
                return join(ls)
            }
            val lineText = "$key = ${if (value) "true" else "false"}"
            if (assignIdx >= 0) {
                replaceAssignment(ls, assignIdx, lineText)
            } else {
                var insertAt = end
                var i = end - 1
                while (i > start) { if (ls[i].trim().isNotEmpty()) { insertAt = i + 1; break }; i-- }
                ls.add(insertAt, lineText)
            }
            return join(ls)
        }
        if (value == null) return tomlText.trim()
        val lineText = "$key = ${if (value) "true" else "false"}"
        val insertAt = rootEndIndex(ls)
        val prefixBlank = if (insertAt > 0 && ls[insertAt - 1].trim().isNotEmpty()) listOf("") else emptyList()
        val suffixBlank = if (insertAt < ls.size && ls[insertAt].trim().isNotEmpty()) listOf("") else emptyList()
        ls.addAll(insertAt, prefixBlank + listOf("[$name]", lineText) + suffixBlank)
        return join(ls)
    }

    /**
     * Upsert a quoted STRING key into a `[name]` section ([value]==null/blank deletes
     * the key, pruning the section if it becomes empty). The string analogue of
     * [upsertSectionBool]; every other line in the file is preserved byte-for-byte,
     * so unrelated blocks (e.g. Grok's `[model.<id>]` / `[session]`) survive untouched.
     */
    fun upsertSectionString(tomlText: String, name: String, key: String, value: String?): String =
        structuredEdit(tomlText) { upsertSectionStringIn(it, name, key, value) }

    private fun upsertSectionStringIn(tomlText: String, name: String, key: String, value: String?): String {
        val ls = lines(tomlText).toMutableList()
        if (upsertOutsideHeader(ls, name.split('.'), key, value?.let { jsonQuote(it) })) return join(ls)
        val sec = sectionRange(ls, name)
        if (sec != null) {
            val (start, end) = sec
            val assignIdx = assignmentIndex(ls, start + 1, end, key)
            if (value == null) {
                if (assignIdx >= 0) replaceAssignment(ls, assignIdx, null)
                val refreshed = sectionRange(ls, name)
                if (refreshed != null) {
                    val (rStart, rEnd) = refreshed
                    val hasEntries = (rStart + 1 until rEnd).any { idx ->
                        val l = ls[idx].trim()
                        l.isNotEmpty() && !l.startsWith("#")
                    }
                    if (!hasEntries) {
                        val before = ls.subList(0, rStart).toMutableList()
                        val after = ls.subList(rEnd, ls.size).toMutableList()
                        while (before.isNotEmpty() && before.last().trim().isEmpty()) before.removeAt(before.size - 1)
                        while (after.isNotEmpty() && after.first().trim().isEmpty()) after.removeAt(0)
                        val merged = if (before.isNotEmpty() && after.isNotEmpty()) before + listOf("") + after else before + after
                        return join(merged)
                    }
                }
                return join(ls)
            }
            val lineText = "$key = ${jsonQuote(value)}"
            if (assignIdx >= 0) {
                replaceAssignment(ls, assignIdx, lineText)
            } else {
                var insertAt = end
                var i = end - 1
                while (i > start) { if (ls[i].trim().isNotEmpty()) { insertAt = i + 1; break }; i-- }
                ls.add(insertAt, lineText)
            }
            return join(ls)
        }
        if (value == null) return tomlText.trim()
        val lineText = "$key = ${jsonQuote(value)}"
        val insertAt = rootEndIndex(ls)
        val prefixBlank = if (insertAt > 0 && ls[insertAt - 1].trim().isNotEmpty()) listOf("") else emptyList()
        val suffixBlank = if (insertAt < ls.size && ls[insertAt].trim().isNotEmpty()) listOf("") else emptyList()
        ls.addAll(insertAt, prefixBlank + listOf("[$name]", lineText) + suffixBlank)
        return join(ls)
    }

    /**
     * Merge Grok's two structured controls into `~/.grok/config.toml` client-side:
     * `permission_mode` under `[ui]`, `default_reasoning_effort` under `[models]`
     * (empty string ⇒ "use default" ⇒ remove the key). This mirrors the server's
     * `apply_grok_structured_config` but preserves every other key/block verbatim —
     * unlike sending `grok_structured` (which omits the web-only custom-model /
     * `[session]` fields and so DELETES them). See AgentsViewModel.makeConfigBody.
     */
    fun patchGrok(tomlText: String, permissionMode: String, reasoningEffort: String): String {
        var out = upsertSectionString(tomlText, "ui", "permission_mode", permissionMode.ifEmpty { null })
        out = upsertSectionString(out, "models", "default_reasoning_effort", reasoningEffort.ifEmpty { null })
        return out
    }

    private fun providerSectionRange(lines: List<String>, provider: String): Pair<Int, Int>? =
        tableRange(lines, listOf("model_providers", provider))

    private fun patchProviderBaseUrl(tomlText: String, provider: String, apiBaseUrl: String): String {
        val prov = provider.trim()
        if (prov.isEmpty()) return tomlText.trim()
        val next = apiBaseUrl.trim()
        val ls = lines(tomlText).toMutableList()
        if (upsertOutsideHeader(ls, listOf("model_providers", prov), "base_url", next.ifEmpty { null }?.let { jsonQuote(it) })) return join(ls)
        val sec = providerSectionRange(ls, prov)
        if (sec != null) {
            val (start, end) = sec
            val baseIdx = assignmentIndex(ls, start + 1, end, "base_url")
            if (next.isEmpty()) {
                if (baseIdx >= 0) replaceAssignment(ls, baseIdx, null)
                return join(ls)
            }
            val lineText = "base_url = ${jsonQuote(next)}"
            if (baseIdx >= 0) replaceAssignment(ls, baseIdx, lineText) else ls.add(end, lineText)
            return join(ls)
        }
        if (next.isEmpty()) return tomlText.trim()
        val appended = tomlText.trim { it == '\n' || it == '\r' || it == '\t' }.trimEnd('\n', '\r')
        val sectionText = "[model_providers.${keySegment(prov)}]\nbase_url = ${jsonQuote(next)}"
        return if (appended.isEmpty()) sectionText else "$appended\n\n$sectionText".trim()
    }

    private fun patchProviderField(tomlText: String, provider: String, key: String, lineText: String): String {
        val prov = provider.trim()
        if (prov.isEmpty()) return tomlText.trim()
        val ls = lines(tomlText).toMutableList()
        if (upsertOutsideHeader(ls, listOf("model_providers", prov), key, lineText.substringAfter("=").trim())) return join(ls)
        val sec = providerSectionRange(ls, prov)
        if (sec != null) {
            val (start, end) = sec
            val fieldIdx = assignmentIndex(ls, start + 1, end, key)
            if (fieldIdx >= 0) {
                replaceAssignment(ls, fieldIdx, lineText)
            } else {
                var insertAt = end
                while (insertAt > start + 1 && ls[insertAt - 1].trim().isEmpty()) insertAt--
                ls.add(insertAt, lineText)
            }
            return join(ls)
        }
        val appended = tomlText.trimEnd('\n', '\r')
        val sectionText = "[model_providers.${keySegment(prov)}]\n$lineText"
        return if (appended.isEmpty()) sectionText else "$appended\n\n$sectionText".trim()
    }

    private fun ensureProviderDefaults(tomlText: String, provider: String): String {
        if (provider.trim() != CODEX_DEFAULT_MODEL_PROVIDER) return tomlText
        var next = tomlText
        val current = extractCodexToml(next)
        val codegBaseUrl = current.providerBaseUrls[CODEX_DEFAULT_MODEL_PROVIDER] ?: ""
        // Only (re)write base_url when non-empty — an empty value means the user
        // cleared it, so leave it deleted rather than re-adding `base_url = ""`.
        if (codegBaseUrl.isNotEmpty()) {
            next = patchProviderField(next, CODEX_DEFAULT_MODEL_PROVIDER, "base_url", "base_url = ${jsonQuote(codegBaseUrl)}")
        }
        next = patchProviderField(next, CODEX_DEFAULT_MODEL_PROVIDER, "name", "name = \"codeg\"")
        next = patchProviderField(next, CODEX_DEFAULT_MODEL_PROVIDER, "wire_api", "wire_api = \"responses\"")
        next = patchProviderField(next, CODEX_DEFAULT_MODEL_PROVIDER, "requires_openai_auth", "requires_openai_auth = true")
        return next
    }

    // endregion

    // region patchCodexConfigTomlText (api_key mode; no model_provider link)

    /** Unchanged for a text with a value left open at its end ([hasUnterminatedValue]); a
     *  leading byte order mark is kept. */
    fun patchCodex(tomlText: String, d: AgentDraft): String = structuredEdit(tomlText) { patchCodexIn(it, d) }

    private fun patchCodexIn(tomlText: String, d: AgentDraft): String {
        var next = tomlText

        next = setRootString(next, "model", d.model)
        next = setRootString(next, "model_reasoning_effort", d.codexReasoningEffort.wire)

        // apiBaseUrl → active provider's base_url (default "codeg" when none set).
        run {
            val toml = extractCodexToml(next)
            val provider = if (toml.modelProvider.trim().isNotEmpty()) toml.modelProvider.trim() else CODEX_DEFAULT_MODEL_PROVIDER
            if (toml.modelProvider.trim().isEmpty() && d.apiBaseUrl.trim().isNotEmpty()) {
                next = setRootString(next, "model_provider", provider)
            }
            next = patchProviderBaseUrl(next, provider, d.apiBaseUrl)
            next = ensureProviderDefaults(next, provider)
        }

        // supports_websockets → active provider (default "codeg" when none set).
        run {
            val toml = extractCodexToml(next)
            val provider = if (toml.modelProvider.trim().isNotEmpty()) toml.modelProvider.trim() else CODEX_DEFAULT_MODEL_PROVIDER
            if (toml.modelProvider.trim().isEmpty()) {
                next = setRootString(next, "model_provider", provider)
            }
            next = patchProviderField(
                next, provider, "supports_websockets",
                "supports_websockets = ${if (d.codexSupportsWebsockets) "true" else "false"}",
            )
            next = ensureProviderDefaults(next, provider)
        }

        // Re-normalize root model / reasoning effort, derive the feature flag.
        val normalized = extractCodexToml(next)
        if (normalized.model.trim().isNotEmpty()) next = setRootString(next, "model", normalized.model)
        next = setRootString(next, "model_reasoning_effort", normalized.modelReasoningEffort.wire)
        val active = if (normalized.modelProvider.trim().isNotEmpty()) normalized.modelProvider.trim() else CODEX_DEFAULT_MODEL_PROVIDER
        val featureOn = normalized.providerSupportsWebsockets[active] ?: false
        next = upsertSectionBool(next, "features", "responses_websockets_v2", if (featureOn) true else null)
        next = upsertSectionBool(next, "features", "skills", if (d.codexSkills) true else null)
        next = setRootString(next, "service_tier", if (d.codexServiceTierFast) "fast" else "")
        // `disable_response_storage` is not written: codex removed it (0.30.0) and reports it as
        // unrecognized; a hand-written value, or its absence, is kept as it is (as on the desktop).

        val trimmed = next.trim()
        return if (trimmed.isEmpty()) "" else "$trimmed\n"
    }

    // endregion
}

/** A structured config.toml save refused: the file has a value left open at its end
 *  ([AgentToml.hasUnterminatedValue]), and any structured edit would run through to the end of
 *  the file. Nothing was written; the raw editor has to close the value first. */
class TomlUnterminatedException :
    IllegalStateException("config.toml has a value that is never closed. Fix it in the raw editor first.")
