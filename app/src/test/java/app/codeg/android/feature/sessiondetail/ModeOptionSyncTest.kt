package app.codeg.android.feature.sessiondetail

import app.codeg.android.core.model.AcpEvent
import app.codeg.android.core.model.AgentType
import app.codeg.android.core.model.SessionConfigKind
import app.codeg.android.core.model.SessionConfigOption
import app.codeg.android.core.model.SessionConfigSelectOption
import app.codeg.android.core.model.SessionModeInfo
import app.codeg.android.core.model.SessionModeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Antigravity's YOLO (#1309): it switches modes through a `mode` config option and never says
 * `current_mode_update`, so the live state keeps the legacy mode list and the mode option in
 * step both ways — the web's `modesFollowingModeOption` / `modeOptionsPointedAt`.
 */
class ModeOptionSyncTest {

    private val modes = SessionModeState(
        currentModeId = "default",
        availableModes = listOf(SessionModeInfo("default"), SessionModeInfo("yolo")),
    )

    private fun modeOption(current: String, id: String = "mode", category: String? = "mode") = SessionConfigOption(
        id = id,
        category = category,
        kind = SessionConfigKind(
            type = "select",
            currentValue = current,
            options = listOf(SessionConfigSelectOption("default"), SessionConfigSelectOption("yolo")),
        ),
    )

    private val withModes = LiveSelectors(AgentType.ANTIGRAVITY, connectionId = "c")
        .foldSelectorPush(AcpEvent.SessionModes(modes), 1)

    @Test
    fun `a catalog whose mode option moved moves the current mode with it`() {
        val state = withModes.foldSelectorPush(AcpEvent.SessionConfigOptions(listOf(modeOption("yolo"))), 2)
        assertEquals("yolo", state.currentModeId?.value)
        assertEquals(2, state.currentModeId?.revision)
    }

    @Test
    fun `a mode option that already agrees restamps nothing`() {
        val state = withModes.foldSelectorPush(AcpEvent.SessionConfigOptions(listOf(modeOption("default"))), 2)
        assertEquals(1, state.currentModeId?.revision)
    }

    @Test
    fun `an option under the mode category whose value is no mode id leaves the mode alone`() {
        // Grok files its effort under the mode category: "high" is not a mode.
        val effort = SessionConfigOption(
            id = "effort", category = "mode",
            kind = SessionConfigKind(type = "select", currentValue = "high", options = listOf(SessionConfigSelectOption("high"))),
        )
        val state = withModes.foldSelectorPush(AcpEvent.SessionConfigOptions(listOf(effort)), 2)
        assertEquals("default", state.currentModeId?.value)
        assertEquals(1, state.currentModeId?.revision)
    }

    @Test
    fun `without a mode catalog there is nothing to follow`() {
        val state = LiveSelectors(AgentType.ANTIGRAVITY).foldSelectorPush(AcpEvent.SessionConfigOptions(listOf(modeOption("yolo"))), 1)
        assertEquals(null, state.currentModeId)
    }

    @Test
    fun `a mode change points the mode option at it, restamping the catalog`() {
        val pushed = withModes.foldSelectorPush(AcpEvent.SessionConfigOptions(listOf(modeOption("default"))), 2)
        val state = pushed.foldSelectorPush(AcpEvent.ModeChanged("yolo"), 3)
        assertEquals("yolo", state.currentModeId?.value)
        assertEquals("yolo", state.configOptions?.value?.single()?.kind?.currentValue)
        assertEquals(3, state.configOptions?.revision)
    }

    @Test
    fun `a mode change leaves options that do not list it, and other categories, untouched`() {
        val other = SessionConfigOption(
            id = "effort", category = "thought_level",
            kind = SessionConfigKind(type = "select", currentValue = "default", options = listOf(SessionConfigSelectOption("yolo"))),
        )
        val pushed = withModes.foldSelectorPush(AcpEvent.SessionConfigOptions(listOf(other)), 2)
        val state = pushed.foldSelectorPush(AcpEvent.ModeChanged("yolo"), 3)
        assertSame(pushed.configOptions, state.configOptions)
    }
}
