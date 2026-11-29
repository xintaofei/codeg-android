package app.codeg.android.feature.sessiondetail

import app.codeg.android.core.model.AgentOptionsSnapshot
import app.codeg.android.core.model.ModelReasoningEfforts
import app.codeg.android.core.model.SessionConfigKind
import app.codeg.android.core.model.SessionConfigOption
import app.codeg.android.core.model.SessionConfigSelectOption
import app.codeg.android.core.network.CodegJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The model list's reasoning-effort ranges — the web's `model-effort-range.test.ts` cases —
 *  and the `reasoning_efforts` field as the response codec reads it (server ≥ 0.48.0). */
class ModelEffortRangesTest {

    private fun model(vararg entries: Pair<String, List<String>?>) = SessionConfigOption(
        id = "model",
        name = "Model",
        kind = SessionConfigKind(
            type = "select",
            currentValue = entries.first().first,
            options = entries.map { (value, efforts) ->
                SessionConfigSelectOption(value, value, null, efforts?.let { ModelReasoningEfforts(it) })
            },
        ),
    )

    private val effort = SessionConfigOption(
        id = "effort",
        name = "Effort",
        category = "thought_level",
        kind = SessionConfigKind(
            type = "select",
            currentValue = "high",
            options = listOf(
                SessionConfigSelectOption("low", "Low"),
                SessionConfigSelectOption("high", "High"),
            ),
        ),
    )

    @Test
    fun `each model gets its first and last level, named as the effort option names them`() {
        val ranges = SessionSettings.modelEffortRanges(
            model("gpt-5.5" to listOf("low", "medium", "high", "xhigh"), "luna" to listOf("low", "max")),
            effort,
        )
        // "Low" from the effort option; "xhigh"/"max" are not in it, so their id is raised.
        assertEquals(mapOf("gpt-5.5" to "Low–Xhigh", "luna" to "Low–Max"), ranges)
    }

    @Test
    fun `a single level shows alone, and an entry naming nothing gets no range`() {
        val ranges = SessionSettings.modelEffortRanges(model("a" to listOf("high"), "b" to null), effort)
        assertEquals(mapOf("a" to "High"), ranges)
    }

    @Test
    fun `nothing shows when every model has the same range, or none names one`() {
        assertTrue(SessionSettings.modelEffortRanges(model("a" to listOf("low", "high"), "b" to listOf("low", "high")), effort).isEmpty())
        // An older server: no entry carries the field.
        assertTrue(SessionSettings.modelEffortRanges(model("a" to null, "b" to null), effort).isEmpty())
    }

    @Test
    fun `the same range on some models still shows when another names none`() {
        val ranges = SessionSettings.modelEffortRanges(model("a" to listOf("low", "high"), "b" to null), null)
        assertEquals(mapOf("a" to "Low–High"), ranges)
    }

    @Test
    fun `the model setting carries the ranges into the sheet, other settings none`() {
        val settings = SessionSettings.build(
            configOptions = listOf(model("a" to listOf("low", "high"), "b" to listOf("high")), effort),
            modes = emptyList(),
            currentModeId = null,
            modeTitle = "Mode",
        )
        assertEquals(mapOf("a" to "Low–High", "b" to "High"), settings.first { it.key == "config:model" }.choice!!.effortRanges)
        assertTrue(settings.first { it.key == "config:effort" }.choice!!.effortRanges.isEmpty())
    }

    @Test
    fun `the response codec reads reasoning_efforts off a model entry, and its absence as null`() {
        val snapshot = CodegJson.response.decodeFromString(
            AgentOptionsSnapshot.serializer(),
            """{"config_options":[{"id":"model","name":"Model","kind":{"type":"select","current_value":"a","options":[
                {"value":"a","name":"A","reasoning_efforts":{"values":["low","max"],"recommended":"max"}},
                {"value":"b","name":"B"}]}}]}""",
        )
        val (a, b) = snapshot.configOptions.single().kind.options
        assertEquals(ModelReasoningEfforts(listOf("low", "max"), "max"), a.reasoningEfforts)
        assertNull(b.reasoningEfforts)
    }
}
