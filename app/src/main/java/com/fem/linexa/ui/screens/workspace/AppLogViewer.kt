package com.fem.linexa.ui.screens.workspace

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HMonoBlock
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.i18n.EmbeddedLinuxSurface
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/** Fixed height of the scrollable log window; long output scrolls inside it. */
private val LOG_WINDOW_HEIGHT = 220.dp

/**
 * the installer/updater log card.
 *
 * The card is a normal item inside the details page's single `LazyColumn` (and
 * inside the peek sheet's scrollable body). Its output sits in a fixed-height
 * window with its own vertical scroll (and horizontal wrap), so a long log
 * never grows the card or the page without bound. The text is selectable and
 * can be copied. The page itself still has exactly one `LazyColumn`.
 *
 * The label is "Recent output", never "Full log": the coordinator keeps only
 * [AppLogModel.BOUNDED_TAIL_CHARS] characters, and the note states that limit
 * using the same constant. Failure text is the manager's own `message`, shown
 * above the output and included in Copy.
 *
 * @param anchor an optional 1dp marker at the very bottom of the card. The
 *   details page attaches a `BringIntoViewRequester` so new lines can follow
 *   the output only while the user is already at the page's end.
 */
@Composable
internal fun AppLogsCard(
    job: AppInstallCoordinator.JobState?,
    modifier: Modifier = Modifier,
    anchor: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val output = AppLogModel.recentOutput(job)
    val reason = AppLogModel.reason(job)
    val copyText = AppLogModel.copyText(job)

    HCard(tight = true, modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.app_detail_logs),
                        style = HavenType.title,
                        color = h.text,
                        modifier = Modifier.semantics { heading() }
                    )
                    Text(
                        text = stringResource(
                            R.string.app_detail_logs_bounded_note,
                            AppLogModel.BOUNDED_TAIL_CHARS
                        ),
                        style = HavenType.small,
                        color = h.muted,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                HButton(
                    label = stringResource(R.string.common_copy),
                    onClick = {
                        clipboard.setText(AnnotatedString(copyText))
                        Toast.makeText(context, R.string.common_copied, Toast.LENGTH_SHORT).show()
                    },
                    variant = HavenButtonVariant.SECONDARY,
                    enabled = copyText.isNotBlank()
                )
            }

            // The manager's exact terminal reason, not a generic "Failed".
            reason?.let {
                Text(
                    text = it,
                    style = HavenType.small,
                    color = h.red,
                    modifier = Modifier
                        .padding(top = 12.dp)
                        // a failure that appears while the user is on
                        // this page is announced once, without moving focus.
                        .semantics { liveRegion = LiveRegionMode.Polite }
                )
            }

            if (output.isNotBlank()) {
                // Command output is technical LTR content even in a Persian
                // (RTL) layout; only the card chrome mirrors.
                EmbeddedLinuxSurface(modifier = Modifier.padding(top = 12.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(LOG_WINDOW_HEIGHT)
                            .clip(RoundedCornerShape(HavenDim.rMonoBlock))
                            .background(h.surface2)
                            .verticalScroll(rememberScrollState())
                    ) {
                        SelectionContainer {
                            HMonoBlock(text = output)
                        }
                    }
                }
            } else if (reason == null) {
                Text(
                    text = stringResource(R.string.app_detail_logs_empty),
                    style = HavenType.small,
                    color = h.muted,
                    modifier = Modifier.padding(top = 12.dp)
                )
            }

            // Zero-height anchor used by the details page's polite follow.
            Box(modifier = anchor.fillMaxWidth().height(1.dp))
        }
    }
}
