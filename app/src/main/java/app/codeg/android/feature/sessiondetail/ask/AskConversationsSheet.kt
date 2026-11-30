package app.codeg.android.feature.sessiondetail.ask

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.designsystem.theme.CodegTheme
import app.codeg.android.feature.sessiondetail.AskListState
import app.codeg.android.feature.sessions.SessionRow

/**
 * The ask conversations filed under this one (desktop Session Details' "Ask conversations"),
 * newest first; a row opens it. Read when the sheet opens.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AskConversationsSheet(
    state: AskListState,
    onRetry: () -> Unit,
    onOpen: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = CodegTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = colors.bgElevated) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val count = (state as? AskListState.Ready)?.rows?.size
            Text(
                if (count != null && count > 0) "${stringResource(R.string.ask_conversations_title)} ($count)" else stringResource(R.string.ask_conversations_title),
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            when (state) {
                AskListState.Idle, AskListState.Loading -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = colors.accent)
                }
                is AskListState.Failed -> Column(Modifier.padding(horizontal = 4.dp)) {
                    Text(stringResource(R.string.ask_conversations_failed, state.message), fontSize = 13.sp, color = colors.danger)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.common_retry), color = colors.accent) }
                }
                is AskListState.Ready -> if (state.rows.isEmpty()) {
                    Text(
                        stringResource(R.string.ask_conversations_empty),
                        fontSize = 13.sp,
                        color = colors.textSecondary,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                    )
                } else {
                    LazyColumn(Modifier.heightIn(max = 480.dp)) {
                        items(state.rows, key = { it.id }) { row ->
                            SessionRow(
                                // An untitled ask reads "New question", as on the desktop.
                                conversation = if (row.trimmedTitle == null) row.copy(title = stringResource(R.string.ask_untitled)) else row,
                                onClick = { onOpen(row.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}
