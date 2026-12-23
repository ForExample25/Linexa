package com.fem.linexa.ui.screens.workspace

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fem.linexa.R
import com.fem.linexa.domain.launcher.AppCompatibilityIssue
import com.fem.linexa.domain.launcher.AppEnvironment
import com.fem.linexa.domain.launcher.AppMetadataFacts
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * the app-details metadata and compatibility panel.
 *
 * Every row is either a catalog declaration ([AppMetadataFacts]) or a real
 * measurement (the installed version). Nothing is inferred:
 *
 *  - a field the catalog did not declare is **hidden**, not filled with a
 *    placeholder;
 *  - an app that is not installed has no version row at all;
 *  - an installed app whose own executable cannot be asked gets the explicit
 *    "Unknown" label — the catalog's version is never substituted;
 *  - a detected arch/libc/capability mismatch is rendered with the reason
 *    (required value vs. measured value), using the same localized strings
 *    the launcher tile already uses.
 *
 * [reportedVersion] is the coordinator's measured post-install/update version
 * when one exists; otherwise the card asks [probeVersion], which runs the
 * app's own `--version` (`AppVersionVerifier`). The probe only happens
 * while the app is measured INSTALLED.
 */
@Composable
fun AppMetadataCard(
    app: LauncherApp,
    environment: AppEnvironment,
    measuredInstalled: AppInstallTracker.InstalledState,
    reportedVersion: String?,
    probeVersion: suspend () -> String?,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val facts = remember(app, environment) { AppMetadataFacts.of(app, environment) }
    val installed = measuredInstalled == AppInstallTracker.InstalledState.INSTALLED
    var version by remember(app.id) { mutableStateOf<VersionDisplay>(VersionDisplay.Hidden) }

    LaunchedEffect(app.id, installed, reportedVersion) {
        if (!installed) {
            version = VersionDisplay.Hidden
            return@LaunchedEffect
        }
        if (reportedVersion != null) {
            version = VersionDisplay.Measured(reportedVersion)
            return@LaunchedEffect
        }
        version = VersionDisplay.Measuring
        val measured = probeVersion()
        version = measured?.let(VersionDisplay::Measured) ?: VersionDisplay.Unknown
    }

    // A v1 entry with nothing declared and no installed version has no panel.
    // Rendering an empty card (or a wall of placeholder rows) would invent a
    // section the catalog never populated.
    if (!facts.hasDeclaredFacts && version == VersionDisplay.Hidden) return

    HCard(modifier = modifier, tight = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp)
        ) {
            Text(
                text = stringResource(R.string.app_detail_metadata_title),
                style = HavenType.title,
                color = h.text,
                modifier = Modifier.semantics { heading() }
            )

            facts.kind?.let {
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_kind),
                    value = it.name
                )
            }
            facts.publisher?.let {
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_publisher),
                    value = it
                )
            }
            facts.license?.let {
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_license),
                    value = it
                )
            }
            facts.sizeLabel?.let {
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_size),
                    value = it
                )
            }
            if (facts.prerequisites.isNotEmpty()) {
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_prerequisites),
                    value = facts.prerequisites.joinToString(", "),
                    mono = true
                )
            }
            if (facts.requires.isNotEmpty()) {
                // The row label already says "Requirements"; reuse only the
                // declared tokens, not the tile's "Requires: …" wrapper.
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_requires),
                    value = facts.requires.joinToString(", ") { displayToken(it.yaml) }
                )
            }
            if (facts.architectures.isNotEmpty()) {
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_arch),
                    value = facts.architectures.joinToString(", "),
                    mono = true
                )
            }
            if (facts.libcs.isNotEmpty()) {
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_libc),
                    value = facts.libcs.joinToString(", ") { it.yaml },
                    mono = true
                )
            }

            val versionRow = version
            if (versionRow != VersionDisplay.Hidden) {
                MetadataRow(
                    label = stringResource(R.string.app_detail_metadata_version),
                    value = when (versionRow) {
                        VersionDisplay.Measuring ->
                            stringResource(R.string.app_detail_metadata_version_measuring)
                        VersionDisplay.Unknown ->
                            stringResource(R.string.app_detail_metadata_version_unknown)
                        is VersionDisplay.Measured -> versionRow.version
                        VersionDisplay.Hidden -> ""
                    },
                    mono = versionRow is VersionDisplay.Measured,
                    muted = versionRow is VersionDisplay.Measuring ||
                        versionRow is VersionDisplay.Unknown
                )
            }

            // An empty issue list means "nothing was disproved", so no green
            // "compatible" badge is invented. Only a real mismatch is stated,
            // and it always carries its measured reason.
            if (facts.compatibility.issues.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.app_detail_metadata_compatibility),
                    style = HavenType.rowTitle,
                    color = h.text,
                    modifier = Modifier.padding(top = 16.dp)
                )
                for (issue in facts.compatibility.issues) {
                    Text(
                        text = compatibilityReason(issue),
                        style = HavenType.small,
                        color = if (issue is AppCompatibilityIssue.UnavailableCapability) {
                            h.amber
                        } else {
                            h.red
                        },
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            }

            Text(
                text = stringResource(R.string.app_detail_metadata_source),
                style = HavenType.small,
                color = h.muted,
                modifier = Modifier.padding(top = 14.dp)
            )
        }
    }
}

/** One label/value row; [mono] is for technical tokens such as a version. */
@Composable
private fun MetadataRow(
    label: String,
    value: String,
    mono: Boolean = false,
    muted: Boolean = false
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = HavenType.small,
            color = h.muted,
            modifier = Modifier.weight(0.42f)
        )
        Text(
            text = value,
            style = if (mono) HavenType.mono12 else HavenType.small,
            color = if (muted) h.muted else h.text,
            modifier = Modifier.weight(0.58f)
        )
    }
}

/** The localized reason for a compatibility issue, identical to the tile's. */
@Composable
private fun compatibilityReason(issue: AppCompatibilityIssue): String = when (issue) {
    is AppCompatibilityIssue.UnsupportedArch -> stringResource(
        R.string.launcher_compat_arch,
        issue.required.joinToString(", "),
        issue.actual
    )
    is AppCompatibilityIssue.UnsupportedLibc -> stringResource(
        R.string.launcher_compat_libc,
        issue.required.joinToString(", ") { it.yaml },
        issue.actual.yaml
    )
    is AppCompatibilityIssue.UnavailableCapability -> stringResource(
        R.string.launcher_compat_capability,
        displayToken(issue.capability.key)
    )
}

/** `network` → `Network`; catalog tokens are ASCII by schema. */
private fun displayToken(token: String): String =
    token.replaceFirstChar { it.uppercaseChar() }

/** The card's version row, including the honest "not measured" states. */
private sealed interface VersionDisplay {
    data object Hidden : VersionDisplay
    data object Measuring : VersionDisplay
    data object Unknown : VersionDisplay
    data class Measured(val version: String) : VersionDisplay
}
