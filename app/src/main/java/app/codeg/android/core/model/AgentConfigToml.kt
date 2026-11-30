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

    private fun parseAssignmentKey(rawLine: String): String? {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) return null
        val eq = line.indexOf('=')
        if (eq <= 0) return null
        val key = line.substring(0, eq).trim()
        if (key.isEmpty() || !Regex("^[A-Za-z0-9_.-]+$").matches(key)) return null
        return key
    }

    private fun jsonDecodeStringLiteral(literal: String): String? = try {
        lenientJson.parseToJsonElement(literal).asStringOrNull()
    } catch (_: Exception) {
        null
    }

    private fun parseStringLiteral(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text[0] == '"') {
            var escaped = false
            var i = 1
            while (i < text.length) {
                val ch = text[i]
                if (escaped) { escaped = false; i++; continue }
                if (ch == '\\') { escaped = true; i++; continue }
                if (ch == '"') {
                    val literal = text.substring(0, i + 1)
                    return jsonDecodeStringLiteral(literal) ?: text.substring(1, i)
                }
                i++
            }
            return null
        }
        if (text[0] == '\'') {
            val end = text.indexOf('\'', startIndex = 1)
            if (end >= 0) return text.substring(1, end)
            return null
        }
        return null
    }

    private fun parseStringAssignment(rawLine: String): Pair<String, String>? {
        val key = parseAssignmentKey(rawLine) ?: return null
        val line = rawLine.trim()
        val eq = line.indexOf('=')
        if (eq < 0) return null
        val value = parseStringLiteral(line.substring(eq + 1)) ?: return null
        return key to value.trim()
    }

    private fun parseBooleanAssignment(rawLine: String): Pair<String, Boolean>? {
        val key = parseAssignmentKey(rawLine) ?: return null
        val line = rawLine.trim()
        val eq = line.indexOf('=')
        if (eq < 0) return null
        val valueText = line.substring(eq + 1).trim()
        if (matchesRe("^(true|false)(?:\\s+#.*)?$", valueText)) {
            return key to valueText.startsWith("true")
        }
        return null
    }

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
        var currentProviderSection: String? = null
        var inFeaturesSection = false
        // Above the first section header: the root table. The same keys under
        // `[profiles.<name>]` apply to that profile alone — read as the root's, a profile's
        // `model` was written back to the root by every patch (the desktop's fix, ported).
        var inRootTable = true

        val all = lines(configTomlText)
        val inString = linesInsideMultilineString(all)
        for ((index, rawLine) in all.withIndex()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || inString[index]) continue
            val header = isSectionHeader(rawLine)
            if (header) inRootTable = false
            // A header's trailing comment (`[features] # flags`) is no part of its name.
            val name = if (header) sectionName(rawLine) else null
            val section = name?.let { capture("^model_providers\\.([A-Za-z0-9_-]+)$", it) }
            if (section != null) {
                currentProviderSection = section
                inFeaturesSection = false
                if (section.trim().isNotEmpty()) providerNames.add(section.trim())
                continue
            }
            if (name == "features") {
                inFeaturesSection = true; currentProviderSection = null; continue
            }
            if (header) {
                currentProviderSection = null; inFeaturesSection = false; continue
            }

            val assignment = parseStringAssignment(rawLine)
            if (assignment != null) {
                val (key, value) = assignment
                if (inRootTable && key == "model") { model = value; continue }
                if (inRootTable && key == "model_provider") { modelProvider = value; continue }
                if (inRootTable && key == "model_reasoning_effort") { reasoning = CodexReasoningEffort.fromWire(value); continue }
                if (currentProviderSection == null && !inFeaturesSection && key == "service_tier") {
                    serviceTierFast = value.lowercase() == "fast"; continue
                }
            }

            val boolean = parseBooleanAssignment(rawLine)
            if (boolean != null) {
                val (key, value) = boolean
                val sec = currentProviderSection
                if (sec != null && key == "supports_websockets") {
                    providerSupportsWs[sec] = value
                    providerNames.add(sec.trim()); continue
                }
                if (inFeaturesSection && key == "responses_websockets_v2") { featureWsV2 = value; continue }
                if (inFeaturesSection && key == "skills") { featureSkills = value; continue }
                val p = capture("^model_providers\\.([A-Za-z0-9_-]+)\\.supports_websockets$", key)
                if (p != null) {
                    providerNames.add(p.trim()); providerSupportsWs[p] = value; continue
                }
                if (key == "features.responses_websockets_v2") { featureWsV2 = value; continue }
                if (key == "features.skills") { featureSkills = value; continue }
            }

            if (assignment == null) continue
            val (key, value) = assignment

            parseAssignmentKey(rawLine)?.let { rawKey ->
                capture("^model_providers\\.([A-Za-z0-9_-]+)\\.", rawKey)?.let { providerNames.add(it.trim()) }
            }
            val sec = currentProviderSection
            if (sec != null && key == "base_url" && value.isNotEmpty()) {
                providerBaseUrls[sec] = value
                providerNames.add(sec.trim()); continue
            }
            val pBase = capture("^model_providers\\.([A-Za-z0-9_-]+)\\.base_url$", key)
            if (pBase != null && value.isNotEmpty()) {
                providerBaseUrls[pBase] = value
                providerNames.add(pBase.trim())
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
        return line.startsWith("[") && matchesRe("^\\[.*\\]\\s*(?:#.*)?$", line)
    }

    /** The table name a `[table]` header opens (trimmed: `[ features ] # x` names `features`), or
     *  null for anything else, `[[array]]` included — the desktop's `tomlSectionHeaderName`. */
    internal fun sectionName(rawLine: String): String? =
        capture("^\\[([^\\[\\]]*)\\]\\s*(?:#.*)?$", rawLine.trim())?.trim()

    /** The lines of table [name]: its header's index and the index of the next header (or the
     *  end), by the same comment- and multi-line-string-aware scan as the root table. */
    private fun tableRange(lines: List<String>, name: String): Pair<Int, Int>? {
        val inString = linesInsideMultilineString(lines)
        var start = -1
        for ((i, l) in lines.withIndex()) {
            if (inString[i]) continue
            if (start < 0) {
                if (sectionName(l) == name) start = i
                continue
            }
            if (isSectionHeader(l)) return start to i
        }
        return if (start < 0) null else start to lines.size
    }

    /**
     * For each line, whether it begins inside a multi-line string (`\"\"\"` or `\'\'\'` opened on
     * an earlier line) and so is string content, not structure — the desktop's
     * `tomlLinesInsideMultilineString`, a lexer of basic and literal strings and comments.
     */
    internal fun linesInsideMultilineString(lines: List<String>): BooleanArray {
        val inside = BooleanArray(lines.size)
        var open: String? = null
        for ((index, line) in lines.withIndex()) {
            inside[index] = open != null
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
                i += 1
            }
        }
        return inside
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
        for (i in 0 until end) if (!inString[i] && parseAssignmentKey(lines[i]) == key) return i
        return -1
    }

    /** The first line in `[from, until)` assigning [key] — never a line of a multi-line
     *  string's content (`base_url = …` written inside a `"""` value is text, not a key). */
    private fun assignmentIndex(lines: List<String>, from: Int, until: Int, key: String): Int {
        val inString = linesInsideMultilineString(lines)
        for (i in from until until) if (!inString[i] && parseAssignmentKey(lines[i]) == key) return i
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

    fun setRootString(tomlText: String, key: String, value: String): String {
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
    fun setRootBool(tomlText: String, key: String, value: Boolean?): String {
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
    fun patchRootBoolLine(tomlText: String, key: String, value: Boolean?): String {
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
        val ls = lines(tomlText)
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

    private fun sectionRange(lines: List<String>, name: String): Pair<Int, Int>? = tableRange(lines, name)

    /**
     * `upsertTomlSectionBooleanKey` ([value]==null deletes the key, pruning the
     * section if it becomes empty).
     */
    fun upsertSectionBool(tomlText: String, name: String, key: String, value: Boolean?): String {
        val ls = lines(tomlText).toMutableList()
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
    fun upsertSectionString(tomlText: String, name: String, key: String, value: String?): String {
        val ls = lines(tomlText).toMutableList()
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
        tableRange(lines, "model_providers.$provider")

    private fun patchProviderBaseUrl(tomlText: String, provider: String, apiBaseUrl: String): String {
        val prov = provider.trim()
        if (prov.isEmpty()) return tomlText.trim()
        val next = apiBaseUrl.trim()
        val ls = lines(tomlText).toMutableList()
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
        val sectionText = "[model_providers.$prov]\nbase_url = ${jsonQuote(next)}"
        return if (appended.isEmpty()) sectionText else "$appended\n\n$sectionText".trim()
    }

    private fun patchProviderField(tomlText: String, provider: String, key: String, lineText: String): String {
        val prov = provider.trim()
        if (prov.isEmpty()) return tomlText.trim()
        val ls = lines(tomlText).toMutableList()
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
        val sectionText = "[model_providers.$prov]\n$lineText"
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

    fun patchCodex(tomlText: String, d: AgentDraft): String {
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
