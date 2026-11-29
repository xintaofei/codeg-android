package app.codeg.android.feature.main

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.codeg.android.R
import app.codeg.android.core.data.Capabilities
import app.codeg.android.core.data.ServerVersion
import app.codeg.android.core.data.VersionStatus
import app.codeg.android.core.designsystem.theme.CodegTheme

/** What the server-version banner says, if anything. */
sealed interface ServerVersionNotice {
    /** The server is older than [ServerVersion.MINIMUM]: shown for as long as it is. */
    data class BelowMinimum(val version: String) : ServerVersionNotice

    /** `/health` did not give a version; gated actions are off until it does. */
    data class Unconfirmed(val reason: String) : ServerVersionNotice

    companion object {
        /** Nothing while checking (that is momentary) or once a supported version is known. */
        fun of(capabilities: Capabilities): ServerVersionNotice? = when (val s = capabilities.status) {
            is VersionStatus.Known -> if (capabilities.isBelowMinimum) BelowMinimum(s.version.toString()) else null
            is VersionStatus.Unknown -> Unconfirmed(s.reason)
            VersionStatus.Checking, VersionStatus.NoServer -> null
        }
    }
}

/** The persistent notice above every server screen: upgrade the server, or the version
 *  could not be confirmed (with the reason and a retry of `/health` only). */
@Composable
fun ServerVersionBanner(notice: ServerVersionNotice, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val colors = CodegTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .background(colors.danger.copy(alpha = 0.1f))
            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = colors.danger,
                modifier = Modifier.padding(top = 2.dp).size(16.dp),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                when (notice) {
                    is ServerVersionNotice.BelowMinimum -> Text(
                        stringResource(R.string.server_version_below_minimum, notice.version, ServerVersion.MINIMUM.toString()),
                        fontSize = 12.sp,
                        color = colors.textPrimary,
                    )
                    is ServerVersionNotice.Unconfirmed -> {
                        Text(
                            stringResource(R.string.server_version_unknown_title),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary,
                        )
                        Text(
                            stringResource(R.string.server_version_unknown_body, notice.reason),
                            fontSize = 12.sp,
                            color = colors.textSecondary,
                        )
                    }
                }
            }
            if (notice is ServerVersionNotice.Unconfirmed) {
                TextButton(onClick = onRetry) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, tint = colors.accent, modifier = Modifier.size(14.dp))
                    Text(stringResource(R.string.common_retry), fontSize = 12.sp, color = colors.accent, modifier = Modifier.padding(start = 4.dp))
                }
            }
        }
    }
}
