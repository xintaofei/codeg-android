package app.codeg.android.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/*
 * Google Antigravity (`agy acp`, server ≥ 0.50.0): the panel's env, its completeness rules, the
 * browser-free sign-in's wire, and the per-model reasoning levels a model-provider binding
 * declares (server ≥ 0.50.1). Ported from the desktop's `antigravity-config-panel.tsx`
 * (`buildAntigravityEnv`, `antigravityIncompleteReason`) and `antigravity-model-levels.tsx`,
 * whose Rust twin is `acp/antigravity_gateway.rs`.
 *
 * Everything is per-agent env written through `acp_update_agent_env`: codeg writes no
 * Antigravity config file, and `agy acp` owns its own credential.
 */

/** The four auth methods `agy acp` advertises, in its order. The pre-rebrand `vertex-ai`
 *  spelling is never written (a second name for one method). */
enum class AntigravityAuthMethod(val wire: String) {
    OAUTH_PERSONAL("oauth-personal"),
    OAUTH_BUSINESS("oauth-business"),
    GEMINI_API_KEY("gemini-api-key"),
    AGENT_PLATFORM("agent-platform");

    /** The two that sign in through Antigravity's own browser flow (and so can be signed out). */
    val usesBrowserSignIn: Boolean get() = this == OAUTH_PERSONAL || this == OAUTH_BUSINESS

    companion object {
        fun of(raw: String?): AntigravityAuthMethod? = entries.firstOrNull { it.wire == raw?.trim() }
    }
}

enum class AntigravityPermissionMode { DEFAULT, TURBO }

/** The env keys the panel reads and writes. */
object AntigravityEnv {
    /** codeg's record of the chosen method: decides which credentials reach the CLI and whether
     *  the handshake authenticates non-interactively. `agy` itself does not read it. */
    const val AUTH_METHOD = "AGY_AUTH_METHOD"
    const val GEMINI_API_KEY = "GEMINI_API_KEY"
    /** Agent Platform's own key; with it set the server suppresses project and location. */
    const val GOOGLE_API_KEY = "GOOGLE_API_KEY"
    const val GOOGLE_CLOUD_PROJECT = "GOOGLE_CLOUD_PROJECT"
    const val GOOGLE_CLOUD_LOCATION = "GOOGLE_CLOUD_LOCATION"
    /** `"1"` launches `agy acp --dangerously-skip-permissions` (Turbo). */
    const val SKIP_PERMISSIONS = "AGY_DANGEROUSLY_SKIP_PERMISSIONS"
    /** `"1"` launches `agy acp --sandbox`. */
    const val SANDBOX = "AGY_SANDBOX"
    /** `"1"` launches `agy acp --disable-telemetry`. */
    const val DISABLE_TELEMETRY = "AGY_DISABLE_TELEMETRY"
    /** A bound model provider's endpoint and key (`agy acp` sends every model call there). */
    const val GATEWAY_URL = "AGY_LLM_GATEWAY_URL"
    const val GATEWAY_API_KEY = "AGY_LLM_GATEWAY_API_KEY"
    /** The CLI's default model: the raw env's; a binding carries it as its `default`. */
    const val DEFAULT_MODEL = "AGY_ACP_DEFAULT_MODEL"

    val GOOGLE_CREDENTIALS = listOf(GEMINI_API_KEY, GOOGLE_API_KEY, GOOGLE_CLOUD_PROJECT, GOOGLE_CLOUD_LOCATION)
}

/** What the panel's form holds (`AntigravityFormValues`). */
data class AntigravityFormValues(
    val method: AntigravityAuthMethod = AntigravityAuthMethod.OAUTH_PERSONAL,
    val permissionMode: AntigravityPermissionMode = AntigravityPermissionMode.DEFAULT,
    val sandbox: Boolean = false,
    val disableTelemetry: Boolean = false,
    val geminiApiKey: String = "",
    val googleApiKey: String = "",
    val gcpProject: String = "",
    val gcpLocation: String = "",
) {
    /** Whether any of the Google method and its credentials differs from [other]. */
    fun googleDiffers(other: AntigravityFormValues): Boolean =
        method != other.method || geminiApiKey != other.geminiApiKey || googleApiKey != other.googleApiKey ||
            gcpProject != other.gcpProject || gcpLocation != other.gcpLocation

    /** The panel's secrets never show in a log or a crash report. */
    override fun toString(): String =
        "AntigravityFormValues(method=$method, permissionMode=$permissionMode, sandbox=$sandbox, " +
            "disableTelemetry=$disableTelemetry, credentials=<redacted>)"

    companion object {
        /** What [env] says (the desktop's `persisted` seed). */
        fun of(env: Map<String, String>): AntigravityFormValues = AntigravityFormValues(
            method = AntigravityConfig.inferMethod(env),
            permissionMode = AntigravityConfig.permissionModeFromEnv(env),
            sandbox = AntigravityConfig.knobOn(env, AntigravityEnv.SANDBOX),
            disableTelemetry = AntigravityConfig.knobOn(env, AntigravityEnv.DISABLE_TELEMETRY),
            geminiApiKey = env[AntigravityEnv.GEMINI_API_KEY].orEmpty(),
            googleApiKey = env[AntigravityEnv.GOOGLE_API_KEY].orEmpty(),
            gcpProject = env[AntigravityEnv.GOOGLE_CLOUD_PROJECT].orEmpty(),
            gcpLocation = env[AntigravityEnv.GOOGLE_CLOUD_LOCATION].orEmpty(),
        )
    }
}

/** What a save does with the two `AGY_LLM_GATEWAY_*` keys. */
sealed interface AntigravityGateway {
    /** Leave them as the raw env has them (a gateway set there by hand, nothing bound). */
    data object Keep : AntigravityGateway

    /** Delete both — unbinding: the URL alone puts a launch on the gateway. */
    data object Clear : AntigravityGateway

    /** The desktop's bound save: the provider's endpoint and key written to them. */
    data class Bound(val url: String, val apiKey: String) : AntigravityGateway {
        override fun toString(): String = "Bound(url=$url, apiKey=<redacted>)"
    }

    /**
     * The phone's bound save. The phone never holds a provider's key, and the launch writes the
     * bound provider's endpoint and key over these keys anyway (`apply_model_provider_env`, a
     * keyless provider as an empty key) — so they are left as stored while the binding still
     * names the same provider and format ([keepStored]), and deleted when it moved: copies of
     * another provider's key must not stay beside another endpoint, where an unbind (which
     * leaves raw gateway keys in force) would send them.
     */
    data class BoundAtLaunch(val keepStored: Boolean) : AntigravityGateway

    val bound: Boolean get() = this is Bound || this is BoundAtLaunch
}

/** Why a form cannot produce a working session (`antigravityIncompleteReason`). */
enum class AntigravityIncomplete { MISSING_GEMINI_API_KEY, MISSING_AGENT_PLATFORM_CONFIG, MISSING_ENTERPRISE_CONFIG }

object AntigravityConfig {
    /** The stored method, defaulting to the browser login. */
    fun inferMethod(env: Map<String, String>): AntigravityAuthMethod =
        AntigravityAuthMethod.of(env[AntigravityEnv.AUTH_METHOD]) ?: AntigravityAuthMethod.OAUTH_PERSONAL

    /** Only an explicit `"1"` / `"true"` (any case, trimmed) turns a launch switch on — the
     *  server's `antigravity_knob_args`. */
    fun knobOn(env: Map<String, String>, key: String): Boolean {
        val v = env[key]?.trim()?.lowercase() ?: return false
        return v == "1" || v == "true"
    }

    fun permissionModeFromEnv(env: Map<String, String>): AntigravityPermissionMode =
        if (knobOn(env, AntigravityEnv.SKIP_PERMISSIONS)) AntigravityPermissionMode.TURBO else AntigravityPermissionMode.DEFAULT

    /**
     * The env to persist — the desktop's `buildAntigravityEnv`, verbatim:
     * 1. [prev] is the base; every other key is kept untouched;
     * 2. the three switches are written explicitly, `"1"` / `"0"`;
     * 3. unbound: the method is written, the four Google credentials deleted, and only the ones
     *    the method reads written back (a value that trims to empty deletes its key);
     *    `agent-platform` with a key writes no project or location (the key suppresses them);
     * 4. bound: the Google method and credentials are not touched at all;
     * 5. [gateway] decides the two gateway keys.
     */
    fun buildEnv(
        prev: Map<String, String>,
        values: AntigravityFormValues,
        gateway: AntigravityGateway = AntigravityGateway.Keep,
    ): Map<String, String> {
        val env = LinkedHashMap(prev)
        fun set(key: String, value: String) {
            val t = value.trim()
            if (t.isNotEmpty()) env[key] = t else env.remove(key)
        }
        env[AntigravityEnv.SKIP_PERMISSIONS] = if (values.permissionMode == AntigravityPermissionMode.TURBO) "1" else "0"
        env[AntigravityEnv.SANDBOX] = if (values.sandbox) "1" else "0"
        env[AntigravityEnv.DISABLE_TELEMETRY] = if (values.disableTelemetry) "1" else "0"
        if (!gateway.bound) {
            env[AntigravityEnv.AUTH_METHOD] = values.method.wire
            AntigravityEnv.GOOGLE_CREDENTIALS.forEach { env.remove(it) }
            when (values.method) {
                AntigravityAuthMethod.GEMINI_API_KEY -> set(AntigravityEnv.GEMINI_API_KEY, values.geminiApiKey)
                AntigravityAuthMethod.AGENT_PLATFORM -> {
                    set(AntigravityEnv.GOOGLE_API_KEY, values.googleApiKey)
                    if (values.googleApiKey.isBlank()) {
                        set(AntigravityEnv.GOOGLE_CLOUD_PROJECT, values.gcpProject)
                        set(AntigravityEnv.GOOGLE_CLOUD_LOCATION, values.gcpLocation)
                    }
                }
                AntigravityAuthMethod.OAUTH_BUSINESS -> {
                    set(AntigravityEnv.GOOGLE_CLOUD_PROJECT, values.gcpProject)
                    set(AntigravityEnv.GOOGLE_CLOUD_LOCATION, values.gcpLocation)
                }
                AntigravityAuthMethod.OAUTH_PERSONAL -> Unit
            }
        }
        when (gateway) {
            AntigravityGateway.Keep -> Unit
            AntigravityGateway.Clear -> {
                env.remove(AntigravityEnv.GATEWAY_URL)
                env.remove(AntigravityEnv.GATEWAY_API_KEY)
            }
            is AntigravityGateway.Bound -> {
                env.remove(AntigravityEnv.GATEWAY_URL)
                env.remove(AntigravityEnv.GATEWAY_API_KEY)
                set(AntigravityEnv.GATEWAY_URL, gateway.url)
                set(AntigravityEnv.GATEWAY_API_KEY, gateway.apiKey)
            }
            is AntigravityGateway.BoundAtLaunch -> if (!gateway.keepStored) {
                env.remove(AntigravityEnv.GATEWAY_URL)
                env.remove(AntigravityEnv.GATEWAY_API_KEY)
            }
        }
        return env
    }

    /**
     * The phone's save: [buildEnv] over the row as it is NOW ([latest]), from the fields the
     * user changed since the panel opened ([baseline] → [form]) — every field left alone takes
     * the latest row's value, and every key no changed field owns comes back exactly as the
     * latest row has it (a switch the desktop flipped meanwhile, a credential typed there, a
     * value's spelling): a switch is written only when it was changed here, and the Google
     * method and credentials only when one of them was. A Google block that is written is
     * written whole, as the desktop does (a credential of another method never stays behind).
     *
     * [googleFromForm]: the Google block as the form has it, every field (the user chose to
     * overwrite Google settings changed elsewhere since the panel opened).
     */
    fun envForSave(
        latest: Map<String, String>,
        baseline: AntigravityFormValues,
        form: AntigravityFormValues,
        gateway: AntigravityGateway,
        googleFromForm: Boolean = false,
    ): Map<String, String> {
        val now = AntigravityFormValues.of(latest)
        fun <T> pick(get: AntigravityFormValues.() -> T): T = if (form.get() != baseline.get()) form.get() else now.get()
        fun <T> google(get: AntigravityFormValues.() -> T): T = if (googleFromForm) form.get() else pick(get)
        val merged = AntigravityFormValues(
            method = google { method },
            permissionMode = pick { permissionMode },
            sandbox = pick { sandbox },
            disableTelemetry = pick { disableTelemetry },
            geminiApiKey = google { geminiApiKey },
            googleApiKey = google { googleApiKey },
            gcpProject = google { gcpProject },
            gcpLocation = google { gcpLocation },
        )
        val out = LinkedHashMap(buildEnv(latest, merged, gateway))
        fun restore(key: String) {
            val stored = latest[key]
            if (stored == null) out.remove(key) else out[key] = stored
        }
        if (form.permissionMode == baseline.permissionMode) restore(AntigravityEnv.SKIP_PERMISSIONS)
        if (form.sandbox == baseline.sandbox) restore(AntigravityEnv.SANDBOX)
        if (form.disableTelemetry == baseline.disableTelemetry) restore(AntigravityEnv.DISABLE_TELEMETRY)
        if (!form.googleDiffers(baseline)) {
            restore(AntigravityEnv.AUTH_METHOD)
            AntigravityEnv.GOOGLE_CREDENTIALS.forEach(::restore)
        }
        return out
    }

    /**
     * Whether [values] can produce a working session — the server's own `auth_required` rules:
     * `gemini-api-key` needs its key; `agent-platform` a key, or both project and location;
     * Gemini Enterprise both project and location; the personal sign-in nothing.
     */
    fun incompleteReason(values: AntigravityFormValues): AntigravityIncomplete? {
        fun has(v: String) = v.isNotBlank()
        return when (values.method) {
            AntigravityAuthMethod.GEMINI_API_KEY ->
                if (has(values.geminiApiKey)) null else AntigravityIncomplete.MISSING_GEMINI_API_KEY
            AntigravityAuthMethod.AGENT_PLATFORM -> when {
                has(values.googleApiKey) -> null
                has(values.gcpProject) && has(values.gcpLocation) -> null
                else -> AntigravityIncomplete.MISSING_AGENT_PLATFORM_CONFIG
            }
            AntigravityAuthMethod.OAUTH_BUSINESS ->
                if (has(values.gcpProject) && has(values.gcpLocation)) null else AntigravityIncomplete.MISSING_ENTERPRISE_CONFIG
            AntigravityAuthMethod.OAUTH_PERSONAL -> null
        }
    }
}

// region Browser-free sign-in (`acp/antigravity_login.rs`; camelCase on the wire)

/** `acp_antigravity_login_start`: the consent link of a pending sign-in. [handle] is passed
 *  back to finish or cancel it. */
@Serializable
data class AntigravityLoginStart(
    val handle: String,
    val authUrl: String,
    val redirectUri: String = "",
    val methodId: String = "",
    val expiresInSecs: Long = LOGIN_EXPIRES_SECS,
) {
    /** The handle and the link stay out of logs. */
    override fun toString(): String = "AntigravityLoginStart(methodId=$methodId, expiresInSecs=$expiresInSecs)"

    companion object {
        /** The server's `LOGIN_EXPIRES_SECS`. */
        const val LOGIN_EXPIRES_SECS = 300L
    }
}

/** `acp_antigravity_login_finish`. [retryable]: the same link takes another paste (codeg
 *  refused this one before sending anything); otherwise the link is spent. */
@Serializable
data class AntigravityLoginOutcome(
    val signedIn: Boolean = false,
    /** The CLI's own words when it refused, already redacted by the server. */
    val message: String? = null,
    val retryable: Boolean = false,
)

// endregion

// region Reasoning levels (`antigravity-model-levels.tsx`, `acp/antigravity_gateway.rs`)

/** The level suffixes `agy acp` groups into its reasoning-level option, in its own order. */
enum class AntigravityLevel(val wire: String) {
    LOW("low"), MEDIUM("medium"), HIGH("high"), XHIGH("xhigh"), MAX("max");

    companion object {
        fun of(raw: String?): AntigravityLevel? = entries.firstOrNull { it.wire == raw }
    }
}

/** One model of the gateway's list and the levels it takes. */
data class AntigravityModelLevels(
    val id: String,
    val levels: List<AntigravityLevel> = emptyList(),
    val defaultLevel: AntigravityLevel? = null,
)

/** An Antigravity binding's model value: the CLI's default model and the gateway's models with
 *  their levels. [models] null is "none listed" (the panel fills the provider's in); an empty
 *  list is one the user emptied, and is kept. */
data class AntigravityBindingModel(
    val default: String? = null,
    val models: List<AntigravityModelLevels>? = null,
)

object AntigravityLevels {
    private val tree = Json { isLenient = true }

    /** The stored value, read leniently: a plain string is the default model; anything
     *  unreadable is nothing. */
    fun parse(raw: String?): AntigravityBindingModel {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return AntigravityBindingModel()
        if (!text.startsWith("{")) return AntigravityBindingModel(default = text)
        val obj = runCatching { tree.parseToJsonElement(text) }.getOrNull() as? JsonObject
            ?: return AntigravityBindingModel()
        val default = (obj["default"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.ifEmpty { null }
        val models = (obj["models"] as? JsonArray)?.mapNotNull { entry ->
            val o = entry as? JsonObject ?: return@mapNotNull null
            val id = (o["id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            if (id.isNullOrEmpty()) return@mapNotNull null
            val picked = (o["levels"] as? JsonArray).orEmpty().mapNotNull { l ->
                AntigravityLevel.of((l as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull)
            }
            val def = AntigravityLevel.of((o["defaultLevel"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull)
            AntigravityModelLevels(id, picked, def?.takeIf { it in picked })
        }
        return AntigravityBindingModel(default, models)
    }

    /**
     * The value to store, or null when it holds nothing: levels in the fixed order; a
     * `defaultLevel` not among them falls back to [defaultLevelOf]; a model without levels has
     * neither key; an emptied list stays as `"models":[]`.
     */
    fun serialize(value: AntigravityBindingModel): String? {
        val default = value.default?.trim()?.ifEmpty { null }
        val rows = value.models?.mapNotNull { row ->
            val id = row.id.trim()
            if (id.isEmpty()) return@mapNotNull null
            val levels = AntigravityLevel.entries.filter { it in row.levels }
            Triple(id, levels, if (levels.isEmpty()) null else row.defaultLevel?.takeIf { it in levels } ?: defaultLevelOf(levels))
        }
        if (default == null && rows == null) return null
        return buildJsonObject {
            default?.let { put("default", it) }
            if (rows != null) putJsonArray("models") {
                for ((id, levels, def) in rows) add(
                    buildJsonObject {
                        put("id", id)
                        if (levels.isNotEmpty()) {
                            putJsonArray("levels") { levels.forEach { add(it.wire) } }
                            def?.let { put("defaultLevel", it.wire) }
                        }
                    },
                )
            }
        }.toString()
    }

    /** The level a model starts on when none is picked: high when it has it, else its first. */
    fun defaultLevelOf(levels: List<AntigravityLevel>): AntigravityLevel? =
        if (AntigravityLevel.HIGH in levels) AntigravityLevel.HIGH else levels.firstOrNull()

    /** The levels Antigravity's own Google catalog gives these models (1.5.19 / 1.5.20). */
    private val KNOWN_LEVELS: Map<String, List<AntigravityLevel>> = mapOf(
        "gemini-4-hydrogen" to listOf(AntigravityLevel.LOW, AntigravityLevel.MEDIUM, AntigravityLevel.HIGH, AntigravityLevel.XHIGH),
        "gemini-3.8-flash" to listOf(AntigravityLevel.LOW, AntigravityLevel.MEDIUM, AntigravityLevel.HIGH),
    )

    /** The models `agy acp` 1.5.20 sends as base id + level; any other it may send as
     *  `<id>-high`, which a gateway is unlikely to know. */
    private val SPLIT_VERIFIED = setOf(
        "gemini-3.6-flash", "gemini-3.7-flash", "gemini-3.8-flash", "gemini-4-argon", "gemini-4-carbon", "gemini-4-hydrogen",
    )

    /** A row for a model just added: the levels the catalog knows for it, or none. */
    fun rowFor(id: String): AntigravityModelLevels {
        val levels = KNOWN_LEVELS[id] ?: return AntigravityModelLevels(id)
        return AntigravityModelLevels(id, levels, defaultLevelOf(levels))
    }

    /** Whether these rows replace the gateway's list at launch: once any model has a level. */
    fun rowsReplaceList(rows: List<AntigravityModelLevels>): Boolean = rows.any { it.levels.isNotEmpty() }

    /** Whether [model] — a bare id or one of its `<id>-<level>` variants — is in the list. */
    fun rowsList(rows: List<AntigravityModelLevels>, model: String): Boolean =
        rows.any { row -> row.id == model || row.levels.any { "${row.id}-${it.wire}" == model } }

    fun splitVerified(id: String): Boolean = id in SPLIT_VERIFIED

    /** The rows for [ids] (trimmed, blank and repeated ones dropped), keeping those already there. */
    fun rowsFor(ids: List<String>, rows: List<AntigravityModelLevels>): List<AntigravityModelLevels> {
        val byId = rows.associateBy { it.id }
        return ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct().map { byId[it] ?: rowFor(it) }
    }

    /** [ids] typed into the add field: split on whitespace and commas (the server refuses an id
     *  holding either). */
    fun splitTyped(text: String): List<String> = text.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }

    /** [row] with [level] ticked or unticked; the default follows when it was the one removed. */
    fun toggle(row: AntigravityModelLevels, level: AntigravityLevel): AntigravityModelLevels {
        val levels = if (level in row.levels) row.levels - level
        else AntigravityLevel.entries.filter { it == level || it in row.levels }
        return row.copy(levels = levels, defaultLevel = row.defaultLevel?.takeIf { it in levels } ?: defaultLevelOf(levels))
    }

    /** The rows a panel shows for [provider]: the binding's when it is the bound one
     *  ([LevelRows.owned]), else its stored models with the levels the catalog knows. */
    fun rowsForProvider(boundProviderId: Int?, bindingModel: String?, provider: ProviderView?): LevelRows {
        val stored = if (provider != null && provider.id == boundProviderId) parse(bindingModel).models else null
        return LevelRows(
            providerId = provider?.id,
            rows = stored ?: provider?.models.orEmpty().map { rowFor(it.id) },
            owned = stored != null,
        )
    }

    /**
     * The binding model a bound save sends: the CLI default model from [env] (dropped when the
     * save moves to another provider and these rows replace the list without it — the launch
     * would otherwise open sessions on a model the new provider may not serve), and the rows
     * when they are the user's or not empty. Also returns the default it kept.
     */
    fun bindingModelFor(env: Map<String, String>, levels: LevelRows, movedProvider: Boolean): String? {
        var default = env[AntigravityEnv.DEFAULT_MODEL]?.trim()?.ifEmpty { null }
        if (default != null && movedProvider && rowsReplaceList(levels.rows) && !rowsList(levels.rows, default)) default = null
        return serialize(AntigravityBindingModel(default, levels.rows.takeIf { levels.owned || it.isNotEmpty() }))
    }
}

/** The level rows a panel shows for one provider. [owned]: a list the user has (or once had —
 *  stored, then even emptied), not the provider's models filled in for them. */
data class LevelRows(val providerId: Int?, val rows: List<AntigravityModelLevels>, val owned: Boolean)

// endregion
