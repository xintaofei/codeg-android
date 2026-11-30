package app.codeg.android.feature.sessiondetail.ask

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.designsystem.component.AgentAvatar
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.core.model.AgentChoice
import app.codeg.android.core.model.AgentType
import app.codeg.android.feature.sessiondetail.AskOutcome
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

/**
 * Ask about a selection (desktop `SelectionAskComposer`): a new conversation, filed under this
 * one, opening with the selection quoted and a mention of this conversation, the caret after it.
 * Its agent defaults to this conversation's; it starts from that agent's defaults, not this
 * conversation's picks — a new conversation does. The sheet stays, with the question, until the
 * row is made; [onCreated] then opens it, and its screen sends the question.
 *
 * [available] false (the server lost Ask, or another server got selected) keeps what was typed
 * on screen but sends nothing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AskComposerSheet(
    initialText: String,
    defaultAgent: AgentType,
    available: Boolean,
    loadAgents: suspend () -> List<AgentChoice>,
    onSubmit: (String, AgentType) -> Deferred<AskOutcome>,
    onCreated: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = CodegTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initialText, TextRange(initialText.length)))
    }
    var agent by rememberSaveable { mutableStateOf(defaultAgent.wire) }
    var agents by remember { mutableStateOf(listOf(AgentChoice.of(defaultAgent))) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        val listed = loadAgents()
        // The conversation's own agent stays offered even when the list can't be read.
        if (listed.isNotEmpty()) agents = (listed + agents).distinctBy { it.type }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !sending },
    )
    ModalBottomSheet(
        onDismissRequest = { if (!sending) onDismiss() },
        sheetState = sheetState,
        containerColor = colors.bgElevated,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.ask_about_this), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
            Text(stringResource(R.string.ask_composer_hint), fontSize = 13.sp, color = colors.textSecondary)
            Text(stringResource(R.string.ask_agent), fontSize = 12.sp, color = colors.textTertiary)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(agents, key = { it.type.wire }) { choice ->
                    FilterChip(
                        selected = choice.type.wire == agent,
                        onClick = { agent = choice.type.wire },
                        enabled = !sending,
                        label = { Text(choice.label) },
                        leadingIcon = { AgentAvatar(choice.type, size = 18.dp) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = colors.accent.copy(alpha = 0.18f)),
                    )
                }
            }
            OutlinedTextField(
                value = field,
                onValueChange = { field = it; error = null },
                enabled = !sending,
                placeholder = { Text(stringResource(R.string.ask_placeholder)) },
                minLines = 4,
                maxLines = 10,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
            val shownError = error ?: if (!available) stringResource(R.string.ask_unsupported) else null
            shownError?.let { Text(it, fontSize = 13.sp, color = colors.danger) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss, enabled = !sending) {
                    Text(stringResource(R.string.common_cancel), color = colors.textSecondary)
                }
                Button(
                    enabled = available && field.text.isNotBlank() && !sending,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                    onClick = {
                        val type = agents.firstOrNull { it.type.wire == agent }?.type ?: defaultAgent
                        sending = true
                        error = null
                        scope.launch {
                            val outcome = onSubmit(field.text, type).await()
                            sending = false
                            if (outcome is AskOutcome.Created) onCreated(outcome.conversationId) else error = askOutcomeText(context, outcome)
                        }
                    },
                ) {
                    if (sending) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.textPrimary)
                    } else {
                        Text(stringResource(R.string.ask_action))
                    }
                }
            }
        }
    }
}

internal fun askOutcomeText(context: Context, outcome: AskOutcome): String? = when (outcome) {
    is AskOutcome.Created -> null
    AskOutcome.Unsupported -> context.getString(R.string.ask_unsupported)
    AskOutcome.VersionPending -> context.getString(R.string.server_version_checking)
    AskOutcome.ServerChanged -> context.getString(R.string.ask_server_changed)
    is AskOutcome.Failed -> context.getString(R.string.ask_failed, outcome.message)
}
