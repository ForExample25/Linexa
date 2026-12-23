package com.fem.linexa.ui.screens.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.domain.runtime.CapabilityGroup
import com.fem.linexa.domain.runtime.CapabilityProbeResult
import com.fem.linexa.domain.runtime.CapabilityStatus
import com.fem.linexa.domain.runtime.LinuxRuntimeCapabilityReport
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostics presentation for [LinuxRuntimeCapabilityReport]. It is embedded
 * in the existing diagnostic viewer — no new screen and no new navigation
 * route. Every group shows an honest roll-up; a sub-check that was not run is
 * never rendered as available.
 */
@Composable
fun LinuxCapabilityPanel(
    report: LinuxRuntimeCapabilityReport,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    HCard(modifier = modifier) {
        Text(
            text = stringResource(R.string.diagnostic_linux_probe_title),
            style = HavenType.body,
            fontWeight = FontWeight.SemiBold,
            color = h.text
        )
        val formatted = formatTimestamp(report.generatedAtMillis)
        Text(
            text = stringResource(R.string.diagnostic_linux_probe_last_run, formatted),
            style = HavenType.small,
            color = h.text2
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.diagnostic_linux_probe_note),
            style = HavenType.small,
            color = h.text2
        )
        Spacer(Modifier.height(10.dp))
        HHairline()

        for (group in CapabilityGroup.entries) {
            val groupResults = report.resultsFor(group)
            if (groupResults.isEmpty()) continue
            Column(modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = group.name,
                        style = HavenType.small,
                        fontWeight = FontWeight.SemiBold,
                        color = h.text,
                        modifier = Modifier.weight(1f)
                    )
                    StatusChip(status = report.groupStatus(group))
                }
                for (result in groupResults) {
                    CapabilityRow(result = result)
                }
            }
            HHairline()
        }
    }
}

@Composable
private fun CapabilityRow(result: CapabilityProbeResult) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = result.capability,
            style = HavenType.small,
            color = h.text2,
            modifier = Modifier.weight(0.62f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        StatusChip(status = result.status)
    }
    val detail = result.reason?.take(180) ?: result.evidence.firstOrNull()?.take(180)
    if (detail != null) {
        Text(
            text = detail,
            style = HavenType.small,
            color = h.muted,
            modifier = Modifier.padding(start = 8.dp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StatusChip(status: CapabilityStatus) {
    val h = HavenTheme.colors
    val label = when (status) {
        CapabilityStatus.AVAILABLE -> stringResource(R.string.diagnostic_linux_probe_status_available)
        CapabilityStatus.UNAVAILABLE -> stringResource(R.string.diagnostic_linux_probe_status_unavailable)
        CapabilityStatus.PERMISSION_DENIED -> stringResource(R.string.diagnostic_linux_probe_status_denied)
        CapabilityStatus.NOT_TESTED -> stringResource(R.string.diagnostic_linux_probe_status_not_tested)
        CapabilityStatus.UNKNOWN -> stringResource(R.string.diagnostic_linux_probe_status_unknown)
    }
    val color = when (status) {
        CapabilityStatus.AVAILABLE -> h.primary
        CapabilityStatus.UNAVAILABLE -> h.red
        CapabilityStatus.PERMISSION_DENIED -> h.amber
        CapabilityStatus.NOT_TESTED -> h.muted
        CapabilityStatus.UNKNOWN -> h.blue
    }
    Text(
        text = label,
        style = HavenType.small.copy(fontWeight = FontWeight.SemiBold),
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(HavenDim.rBadge))
            .background(if (status == CapabilityStatus.AVAILABLE) h.tint else h.surface2)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    )
}

private fun formatTimestamp(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
