package com.fem.linexa.ui.screens.workspace

import android.Manifest
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.fem.linexa.R
import com.fem.linexa.data.Feature
import com.fem.linexa.data.WorkspaceFeatureResolution
import com.fem.linexa.domain.runtime.FEATURE_DESKTOP
import com.fem.linexa.domain.runtime.FEATURE_GPU
import com.fem.linexa.domain.workspace.access.AuthorizationState
import com.fem.linexa.domain.workspace.access.CapabilityGovernance
import com.fem.linexa.domain.workspace.access.CapabilitySupport
import com.fem.linexa.domain.workspace.access.ProfileResolutionResult
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.graphics.VirglHostServer
import com.fem.linexa.service.runtime.features.AudioBridgeProvisioner
import com.fem.linexa.service.runtime.features.AudioFeatureState
import com.fem.linexa.service.runtime.features.ClipboardBridgeProvisioner
import com.fem.linexa.service.runtime.features.ClipboardFeatureState
import com.fem.linexa.service.runtime.features.FeatureSettings
import com.fem.linexa.service.runtime.features.MicBridgeProvisioner
import com.fem.linexa.service.runtime.features.MicFeatureState
import com.fem.linexa.service.runtime.features.NotificationFeatureState
import com.fem.linexa.service.runtime.features.NotifySendProvisioner
import com.fem.linexa.service.runtime.features.OpenUrlFeatureState
import com.fem.linexa.service.runtime.features.SshFeatureState
import com.fem.linexa.service.runtime.features.SshdProvisioner
import com.fem.linexa.service.runtime.features.XdgOpenProvisioner
import com.fem.linexa.ui.components.FeatureDetailLine
import com.fem.linexa.ui.components.FeatureDetailTone
import com.fem.linexa.ui.components.FeatureItem
import com.fem.linexa.service.runtime.features.DesktopRunMode
import com.fem.linexa.ui.components.haven.HBadge
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.components.haven.HRic
import com.fem.linexa.ui.components.haven.HSectionHeader
import com.fem.linexa.ui.components.haven.HavenBadgeKind
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.permissions.MicrophonePermissionUiState
import com.fem.linexa.ui.permissions.NotificationPermissionUiState
import com.fem.linexa.ui.permissions.canRequestMicrophonePermission
import com.fem.linexa.ui.permissions.canRequestNotificationPermission
import com.fem.linexa.ui.permissions.hostingActivity
import com.fem.linexa.ui.permissions.microphonePermissionGranted
import com.fem.linexa.ui.permissions.microphonePermissionUiState
import com.fem.linexa.ui.permissions.notificationPermissionGranted
import com.fem.linexa.ui.permissions.notificationPermissionUiState
import com.fem.linexa.ui.permissions.openAppMicrophoneSettings
import com.fem.linexa.ui.permissions.openAppNotificationSettings
import com.fem.linexa.ui.permissions.rememberMicrophonePermissionLauncher
import com.fem.linexa.ui.permissions.rememberNotificationPermissionLauncher
import com.fem.linexa.ui.theme.Spacing
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType

/**
 * the Features tab is a *controlled* list — the toggle state lives in
 * the ViewModel/repository (persisted per workspace), not in local composable
 * state. [toggles] is the effective map (id → enabled, resolved from built-in
 * defaults + config.yaml `linexa.features` + persisted user toggles) and
 * [onToggleChange] persists every change. Keeping this stateless means a
 * toggle can never silently diverge from what the runtime actually applies.
 *
 *  adds the **Permissions & Integrations** section inside this tab. It
 * renders the same typed resolution the runtime uses (profile default,
 * explicit override, Android grant, effective state, build support) instead of
 * one boolean. Only `FEATURE_TOGGLE` capabilities get a switch; profile-policy
 * rows (`custom_bind_mounts`) and planned/unsupported rows never do.
 *
 * The notification permission action is deliberately explicit: this screen
 * never launches the system dialog on entry. Returning from the dialog or the
 * system settings triggers [onNotificationPermissionChanged], so the resolver
 * is recomputed against the real grant.
 */
@Composable
fun FeaturesTab(
    features: List<Feature>,
    toggles: Map<String, Boolean>,
    onToggleChange: (featureId: String, enabled: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    settings: FeatureSettings = FeatureSettings(),
    onSettingsChange: (FeatureSettings) -> Unit = {},
    workspaceId: String? = null,
    binder: RuntimeBinder? = null,
    /**
     * The persisted Web Desktop activation state. In Web mode this is exactly
     * the canonical toggle; the Desktop card's Web-only switch reads it and
     * writes back through [onToggleChange]. VNC mode hides that switch.
     */
    webDesktopEnabled: Boolean = false,
    /**
     * the GPU degradation reason from [com.fem.linexa.service.runtime.WorkspaceHealthRegistry],
     * or null while healthy/stopped. The registry is the source of truth for a
     * runtime failure; the binary probe below is the source of truth for
     * "this build cannot provide the feature at all".
     */
    gpuDegradedReason: String? = null,
    /** the authoritative typed resolution, or null in previews/tests. */
    resolution: ProfileResolutionResult? = null,
    runtimeRunning: Boolean = false,
    featureToggleError: FeatureToggleError? = null,
    restartRequired: Set<WorkspaceCapability> = emptySet(),
    /**  health detail: code names + bind index, never prose or paths. */
    launchPolicyDegraded: String? = null,
    onClearFeatureToggleError: () -> Unit = {},
    onNotificationPermissionChanged: () -> Unit = {},
    viewModel: FeaturesViewModel = hiltViewModel()
) {
    // The shipped APK is the only thing that decides availability: three stat
    // calls, computed once per tab instance, never inferred from a runtime
    // failure or from the persisted toggle.
    val context = LocalContext.current
    val gpuAvailability = remember(context) {
        // A context without a native library directory (some test hosts) has no
        // VirGL binaries either: probe the empty path and report unavailable
        // rather than dereferencing a null platform field.
        VirglHostServer.probe(context.applicationInfo.nativeLibraryDir.orEmpty())
    }
    val sshState by viewModel.sshState.collectAsState()
    val notificationState by viewModel.notificationState.collectAsState()
    val clipboardState by viewModel.clipboardState.collectAsState()
    val audioState by viewModel.audioState.collectAsState()
    val micState by viewModel.micState.collectAsState()
    val openUrlState by viewModel.openUrlState.collectAsState()
    // 2026-09-02 (guided desktop installer,): the guided install
    // state machine, rendered by the Desktop settings panel.
    val desktopInstallState by viewModel.desktopInstallState.collectAsState()
    val sshToggled = toggles[SshdProvisioner.FEATURE_SSH]
        ?: features.firstOrNull { it.id == SshdProvisioner.FEATURE_SSH }?.enabledByDefault
        ?: false
    val notificationsToggled = toggles[NotifySendProvisioner.FEATURE_NOTIFICATIONS]
        ?: features.firstOrNull { it.id == NotifySendProvisioner.FEATURE_NOTIFICATIONS }?.enabledByDefault
        ?: false
    val clipboardToggled = toggles[ClipboardBridgeProvisioner.FEATURE_CLIPBOARD]
        ?: features.firstOrNull { it.id == ClipboardBridgeProvisioner.FEATURE_CLIPBOARD }?.enabledByDefault
        ?: false
    val audioToggled = toggles[AudioBridgeProvisioner.FEATURE_AUDIO]
        ?: features.firstOrNull { it.id == AudioBridgeProvisioner.FEATURE_AUDIO }?.enabledByDefault
        ?: false
    val micToggled = toggles[MicBridgeProvisioner.FEATURE_MIC]
        ?: features.firstOrNull { it.id == MicBridgeProvisioner.FEATURE_MIC }?.enabledByDefault
        ?: false
    val openUrlToggled = toggles[XdgOpenProvisioner.FEATURE_OPEN_URL]
        ?: features.firstOrNull { it.id == XdgOpenProvisioner.FEATURE_OPEN_URL }?.enabledByDefault
        ?: false
    // The Desktop settings card is part of the Features tab, not a panel inside
    // a feature row (concept frame `fr-feat`): the legacy Desktop row with its
    // enable switch has been superseded by this card, which is rendered once,
    // below the grouped feature rows, whenever the workspace exposes the
    // Desktop feature. It is the tab's only Desktop surface now.
    val desktopFeature = features.firstOrNull { it.id == FEATURE_DESKTOP }

    // the notification grant is a platform fact, not a Room row. It
    // is re-queried on resume (returning from the dialog or system settings)
    // and the resolver is asked to rebuild, so a granted permission cannot
    // leave the row stuck on "waiting".
    var notificationPermissionRequested by rememberSaveable { mutableStateOf(false) }
    var accessRefreshKey by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessRefreshKey++
                onNotificationPermissionChanged()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val notificationGranted = remember(accessRefreshKey) {
        notificationPermissionGranted(context)
    }
    val notificationPermission = notificationPermissionUiState(
        sdkInt = Build.VERSION.SDK_INT,
        granted = notificationGranted,
        requested = notificationPermissionRequested,
        canAskAgain = remember(accessRefreshKey, notificationPermissionRequested) {
            canRequestNotificationPermission(context.hostingActivity())
        }
    )
    val notificationLauncher = rememberNotificationPermissionLauncher {
        notificationPermissionRequested = true
        accessRefreshKey++
        onNotificationPermissionChanged()
    }

    // Microphone permission: same platform-fact model as notifications, but
    // requested only when the user turns Microphone on (or taps the explicit
    // card action). The persisted toggle is NOT turned on before a grant, so
    // the switch can never imply capture is active while Android denies it.
    var microphonePermissionRequested by rememberSaveable { mutableStateOf(false) }
    var pendingMicEnable by rememberSaveable { mutableStateOf(false) }
    val microphoneGranted = remember(accessRefreshKey) {
        microphonePermissionGranted(context)
    }
    val microphonePermission = microphonePermissionUiState(
        granted = microphoneGranted,
        requested = microphonePermissionRequested,
        canAskAgain = remember(accessRefreshKey, microphonePermissionRequested) {
            canRequestMicrophonePermission(context.hostingActivity())
        }
    )
    val microphoneLauncher = rememberMicrophonePermissionLauncher { granted ->
        val enableAfterGrant = pendingMicEnable
        pendingMicEnable = false
        microphonePermissionRequested = true
        accessRefreshKey++
        if (granted) {
            if (enableAfterGrant && !micToggled) {
                onToggleChange(MicBridgeProvisioner.FEATURE_MIC, true)
            }
            if (enableAfterGrant || micToggled) {
                viewModel.setMicEnabled(true)
            }
        }
        onNotificationPermissionChanged()
    }

    val gpuFeature = features.firstOrNull { it.id == FEATURE_GPU }
    val gpuDisplay = GpuFeatureDisplay.resolve(
        enabled = toggles[FEATURE_GPU] ?: gpuFeature?.enabledByDefault ?: false,
        availability = gpuAvailability,
        degradedReason = gpuDegradedReason
    )

    val effectiveResolution = resolution ?: WorkspaceFeatureResolution.resolve(
        attributes = emptyMap(),
        featureToggles = toggles
    )
    val authorizationOverrides = mapOf(
        WorkspaceCapability.NOTIFICATIONS_OUT to notificationPermission.toAuthorizationState(),
        WorkspaceCapability.AUDIO_INPUT to microphonePermission.toAuthorizationState()
    )
    val runtimeSignals = mapOf(
        WorkspaceCapability.SSH_SERVER to when (sshState) {
            is SshFeatureState.Running -> CapabilityRuntimeSignal.RUNNING
            is SshFeatureState.Failed -> CapabilityRuntimeSignal.ERROR
            else -> CapabilityRuntimeSignal.NONE
        },
        WorkspaceCapability.NOTIFICATIONS_OUT to when (notificationState) {
            is NotificationFeatureState.Active -> CapabilityRuntimeSignal.RUNNING
            is NotificationFeatureState.Blocked -> CapabilityRuntimeSignal.DEGRADED
            is NotificationFeatureState.Failed -> CapabilityRuntimeSignal.ERROR
            else -> CapabilityRuntimeSignal.NONE
        },
        WorkspaceCapability.CLIPBOARD to when (clipboardState) {
            is ClipboardFeatureState.Active -> CapabilityRuntimeSignal.RUNNING
            is ClipboardFeatureState.Failed -> CapabilityRuntimeSignal.ERROR
            else -> CapabilityRuntimeSignal.NONE
        },
        WorkspaceCapability.AUDIO_OUTPUT to when (audioState) {
            is AudioFeatureState.Active -> CapabilityRuntimeSignal.RUNNING
            is AudioFeatureState.Unsupported,
            is AudioFeatureState.Conflict -> CapabilityRuntimeSignal.DEGRADED
            is AudioFeatureState.Failed -> CapabilityRuntimeSignal.ERROR
            else -> CapabilityRuntimeSignal.NONE
        },
        WorkspaceCapability.AUDIO_INPUT to when (micState) {
            is MicFeatureState.Active -> CapabilityRuntimeSignal.RUNNING
            is MicFeatureState.Unsupported,
            is MicFeatureState.Conflict -> CapabilityRuntimeSignal.DEGRADED
            is MicFeatureState.Failed -> CapabilityRuntimeSignal.ERROR
            else -> CapabilityRuntimeSignal.NONE
        },
        WorkspaceCapability.GPU_ACCELERATION to when (gpuDisplay.state) {
            GpuFeatureDisplay.State.ON -> CapabilityRuntimeSignal.RUNNING
            GpuFeatureDisplay.State.DEGRADED -> CapabilityRuntimeSignal.DEGRADED
            else -> CapabilityRuntimeSignal.NONE
        },
        WorkspaceCapability.SHARED_STORAGE to if (runtimeRunning) {
            CapabilityRuntimeSignal.RUNNING
        } else {
            CapabilityRuntimeSignal.NONE
        }
    )
    val capabilityRows = PermissionsIntegrationsModel.rows(
        resolution = effectiveResolution,
        runtimeSignals = runtimeSignals,
        authorizationOverrides = authorizationOverrides,
        restartPending = restartRequired,
        workspaceRunning = runtimeRunning,
        // The shipped APK decides GPU availability (missing VirGL binaries),
        // not the resolver: an enabled row must not read "Enabled" beneath an
        // "Unavailable in this build" status line.
        supportOverrides = if (gpuDisplay.state == GpuFeatureDisplay.State.UNAVAILABLE) {
            mapOf(WorkspaceCapability.GPU_ACCELERATION to CapabilitySupport.UNSUPPORTED)
        } else {
            emptyMap()
        }
    )
    val rowsByCapability = capabilityRows.associateBy { it.capability }
    val launchDiagnostics = parseLaunchPolicyDetail(launchPolicyDegraded)
    val accessDiagnostics = effectiveResolution.diagnostics
        .map { stringResource(accessDiagnosticMessageRes(it.code)) }
        .distinct()
    val restartVisible = capabilityRows.any { it.restartRequired }

    // Attach the graph-scoped binder (never bound here —) and converge the
    // guest to the PERSISTED toggle: an already-running daemon shows as
    // Running, and a toggle that was enabled while the workspace was stopped
    // (SshFeatureState.Unavailable) starts now that a session is live.
    //
    // Keyed on the binder identity only — deliberately NOT on `sshToggled`. A
    // toggle tap is already handled by `onCheckedChange` below; re-keying on
    // the persisted value would fire a second reconcile right after it and
    // overwrite a `Failed` reason with a silent retry. 's settings are
    // read here for the same reason and are likewise not part of the key: an
    // edit is applied (or not) by its own handler, per the KDoc.
    LaunchedEffect(workspaceId, binder) {
        if (workspaceId != null && binder != null) {
            // Fail-open at the last boundary: the attach + one-shot syncs below
            // already reconcile defensively, but a REAL binder on a live
            // workspace touches guest exec and daemon probes no JVM harness
            // can reproduce. An unexpected throw here must never take the app
            // down — the tab renders with Disabled states instead (2026-08-28
            // on-device Features-crash report; the composition itself is
            // pinned clean by FeaturesTabCrashReproTest +
            // WorkspaceSegmentsCrashReproTest).
            try {
                viewModel.attachBinder(workspaceId, binder)
                viewModel.syncSshOnAttach(sshToggled, settings.sshPort)
                // same one-shot convergence for the notification shim. Its
                // supervisor is injected (not binder-derived), but the attach is
                // still gated on a binder so the tab only acts once the workspace
                // session it belongs to is actually bound.
                viewModel.syncNotificationsOnAttach(notificationsToggled)
                // same for the clipboard bridge.
                viewModel.syncClipboardOnAttach(clipboardToggled, settings.selectedAliases)
                // same for the audio bridge.
                viewModel.syncAudioOnAttach(audioToggled)
                // Microphone: default off, so an off toggle runs nothing; on
                // reconciles and reports PermissionDenied without guest work
                // when RECORD_AUDIO is missing.
                viewModel.syncMicOnAttach(micToggled)
                // same for the xdg-open shim.
                viewModel.syncOpenUrlOnAttach(openUrlToggled)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.fem.linexa.core.logging.Logger.e(
                    "FeaturesTab",
                    "Feature sync on attach failed for $workspaceId — continuing with default states",
                    e
                )
            }
        }
    }

    // Returning from system settings with a grant while the persisted toggle is
    // already on: the supervisor had reported PermissionDenied (no guest work
    // done), so converge now that capture is actually allowed.
    LaunchedEffect(micToggled, microphonePermission, workspaceId, binder, micState) {
        if (workspaceId != null && binder != null && micToggled &&
            microphonePermission == MicrophonePermissionUiState.GRANTED &&
            micState is MicFeatureState.PermissionDenied
        ) {
            viewModel.setMicEnabled(true)
        }
    }

    // which row is expanded. Local — it is pure view state with no
    // meaning to the runtime — but `rememberSaveable` so a rotation does not
    // collapse a panel mid-edit, and single-valued so two panels are never open
    // competing for a small screen.
    var expandedFeatureId by rememberSaveable { mutableStateOf<String?>(null) }

    // HAVEN fix: this segment now lives INSIDE WorkspaceScreen's vertical
    // scroll. A LazyColumn there would measure with infinite height and crash
    // the tab (the reported Features crash) — and the list is small enough
    // that a plain Column is both correct and cheaper.
    //
    // Concept frame `fr-feat`: all rows live in ONE `card tight` with
    // hairline dividers between them — not a stack of separate cards.
    //
    // UI/UX spacing fix: no extra padding here. The workspace screen already
    // insets this scroll column by HavenDim.screenH horizontally (the SAME
    // inset the Commands and Settings segments use); a second 20dp horizontal
    // padding on this Column doubled the inset to 40dp and made the card read
    // as squeezed toward the middle, and the vertical 16dp fought the
    // segment control's own 20dp bottom gap. Rhythm comes from the shared
    // layers, exactly like every other segment.
    Column(modifier = modifier.fillMaxWidth()) {
        HSectionHeader(stringResource(R.string.workspace_permissions_title))
        Text(
            text = stringResource(R.string.workspace_permissions_subtitle),
            style = HavenType.desc,
            color = HavenTheme.colors.text2,
            modifier = Modifier.padding(bottom = 12.dp)
        )
        ProfileSummaryCard(
            resolution = effectiveResolution,
            restartVisible = restartVisible
        )
        if (featureToggleError != null) {
            Spacer(modifier = Modifier.height(12.dp))
            ToggleErrorCard(error = featureToggleError, onDismiss = onClearFeatureToggleError)
        }
        if (notificationPermission == NotificationPermissionUiState.NOT_GRANTED ||
            notificationPermission == NotificationPermissionUiState.DENIED
        ) {
            Spacer(modifier = Modifier.height(12.dp))
            NotificationPermissionCard(
                state = notificationPermission,
                onGrant = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                onOpenSettings = { openAppNotificationSettings(context) }
            )
        }
        if (microphonePermission != MicrophonePermissionUiState.GRANTED &&
            (micToggled || microphonePermissionRequested)
        ) {
            Spacer(modifier = Modifier.height(12.dp))
            MicrophonePermissionCard(
                state = microphonePermission,
                onGrant = {
                    pendingMicEnable = false
                    microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
                onOpenSettings = { openAppMicrophoneSettings(context) }
            )
        }
        if (accessDiagnostics.isNotEmpty() || launchDiagnostics.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            DiagnosticsCard(
                accessMessages = accessDiagnostics,
                launchDiagnostics = launchDiagnostics
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.workspace_permissions_integrations_title),
            style = HavenType.section,
            color = HavenTheme.colors.muted,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        // The legacy Desktop row (its switch, "VNC desktop" summary and
        // "Off by default" detail lines) is gone: the standalone card below is
        // the newer, single Desktop surface. Filtering the feature out here
        // keeps the grouped rows' hairline dividers correct.
        val featureRows = features.filterNot { it.id == FEATURE_DESKTOP }
        HCard(tight = true) {
            featureRows.forEachIndexed { index, feature ->
                if (index > 0) {
                    HHairline()
                }
                val isSsh = feature.id == SshdProvisioner.FEATURE_SSH
                val isNotifications = feature.id == NotifySendProvisioner.FEATURE_NOTIFICATIONS
                val isClipboard = feature.id == ClipboardBridgeProvisioner.FEATURE_CLIPBOARD
                val isAudio = feature.id == AudioBridgeProvisioner.FEATURE_AUDIO
                val isMic = feature.id == MicBridgeProvisioner.FEATURE_MIC
                val isOpenUrl = feature.id == XdgOpenProvisioner.FEATURE_OPEN_URL
                val isGpu = feature.id == FEATURE_GPU
                val gpuStatusIsError = gpuDisplay.state == GpuFeatureDisplay.State.DEGRADED ||
                    gpuDisplay.state == GpuFeatureDisplay.State.UNAVAILABLE
                val configurable = FeatureConfig.isConfigurable(feature.id)
                val capability = WorkspaceCapability.forFeatureId(feature.id)
                val row = capability?.let { rowsByCapability[it] }
                FeatureItem(
                    iconRes = feature.iconRes,
                    title = stringResource(feature.titleRes),
                    description = stringResource(feature.descriptionRes),
                    checked = if (isGpu) {
                        gpuDisplay.checked
                    } else {
                        row?.toggleChecked ?: (toggles[feature.id] ?: feature.enabledByDefault)
                    },
                    onCheckedChange = { enabled ->
                        if (isMic) {
                            when {
                                !enabled -> {
                                    onToggleChange(feature.id, false)
                                    viewModel.setMicEnabled(false)
                                }
                                microphonePermission == MicrophonePermissionUiState.GRANTED -> {
                                    onToggleChange(feature.id, true)
                                    viewModel.setMicEnabled(true)
                                }
                                microphonePermission == MicrophonePermissionUiState.NOT_GRANTED -> {
                                    // Ask first; persist the toggle only after a grant.
                                    pendingMicEnable = true
                                    microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                                else -> openAppMicrophoneSettings(context)
                            }
                        } else {
                            onToggleChange(feature.id, enabled)
                            if (isSsh) viewModel.setSshEnabled(enabled, settings.sshPort)
                            if (isNotifications) viewModel.setNotificationsEnabled(enabled)
                            if (isClipboard) viewModel.setClipboardEnabled(enabled, settings.selectedAliases)
                            if (isAudio) viewModel.setAudioEnabled(enabled)
                            if (isOpenUrl) viewModel.setOpenUrlEnabled(enabled)
                        }
                    },
                    statusText = when {
                        isSsh -> sshStatusText(sshState)
                        isNotifications -> notificationStatusText(notificationState)
                        isClipboard -> clipboardStatusText(clipboardState)
                        isAudio -> audioStatusText(audioState)
                        isMic -> micStatusText(micState)
                        isOpenUrl -> openUrlStatusText(openUrlState)
                        isGpu -> when (gpuDisplay.state) {
                            GpuFeatureDisplay.State.ON ->
                                stringResource(R.string.feature_gpu_status_on)
                            GpuFeatureDisplay.State.DEGRADED -> stringResource(
                                R.string.feature_gpu_status_degraded,
                                gpuDisplay.detail.orEmpty()
                            )
                            GpuFeatureDisplay.State.UNAVAILABLE -> stringResource(
                                R.string.feature_gpu_status_unavailable,
                                gpuDisplay.detail.orEmpty()
                            )
                            GpuFeatureDisplay.State.OFF -> null
                        }
                        else -> null
                    },
                    statusIsError = (isSsh && sshState is SshFeatureState.Failed) ||
                        (isNotifications && notificationState is NotificationFeatureState.Failed) ||
                        (isClipboard && clipboardState is ClipboardFeatureState.Failed) ||
                        (isAudio && audioState is AudioFeatureState.Failed) ||
                        (isMic && (micState is MicFeatureState.Failed ||
                            micState is MicFeatureState.PermissionDenied)) ||
                        (isGpu && gpuStatusIsError),
                    busy = isSsh && sshState.isInProgress(),
                    toggleEnabled = (row?.toggleVisible ?: true) &&
                        (if (isGpu) gpuDisplay.toggleEnabled else true),
                    summaryText = FeatureConfig.summary(feature.id, settings)?.let { summaryText(it) },
                    detailLines = if (row != null) {
                        capabilityDetailLines(
                            row = row,
                            legacy = effectiveResolution.isLegacy,
                            permission = notificationPermission,
                            microphonePermission = microphonePermission
                        )
                    } else {
                        emptyList()
                    },
                    stateDescription = if (row != null) capabilityStateLabel(row.state) else null,
                    expanded = expandedFeatureId == feature.id,
                    onExpandedChange = if (configurable) {
                        { open -> expandedFeatureId = if (open) feature.id else null }
                    } else {
                        null
                    },
                    settingsContent = when {
                        isSsh -> {
                            {
                                SshSettingsPanel(
                                    settings = settings,
                                    onSettingsChange = onSettingsChange,
                                    // Only a live daemon has a port to disagree
                                    // with the setting; every other state has none.
                                    runningPort = (sshState as? SshFeatureState.Running)?.port
                                )
                            }
                        }
                        isClipboard -> {
                            {
                                ClipboardSettingsPanel(
                                    settings = settings,
                                    onSettingsChange = { next ->
                                        onSettingsChange(next)
                                        // Applied on the spot, unlike the SSH port —
                                        // and gated on the toggle so a panel edit can
                                        // never enable a feature that is switched off.
                                        viewModel.applyClipboardAliases(
                                            toggleEnabled = clipboardToggled,
                                            aliases = next.selectedAliases
                                        )
                                    }
                                )
                            }
                        }
                        else -> null
                    }
                )
            }
        }

        // Concept frame `fr-feat`: the Desktop controls are their own `card dsk`
        // BELOW the grouped rows. The legacy row (switch + summary) has been
        // removed; this card is the one Desktop surface here. Web mode's enable
        // control is a section of this card, not a restored feature row, and it
        // writes the canonical toggle through onToggleChange (→ ViewModel).
        // Rendered whenever the workspace exposes the feature, so the run mode,
        // resolution and touch mapping stay visible instead of a row summary.
        if (desktopFeature != null) {
            Spacer(modifier = Modifier.height(12.dp))
            HCard {
                Text(
                    text = stringResource(R.string.feature_desktop_title),
                    style = HavenType.title,
                    color = HavenTheme.colors.text
                )
                Spacer(modifier = Modifier.height(12.dp))
                DesktopSettingsPanel(
                    settings = settings,
                    onSettingsChange = onSettingsChange,
                    webEnabled = webDesktopEnabled,
                    onWebEnabledChange = { enabled -> onToggleChange(FEATURE_DESKTOP, enabled) },
                    installState = desktopInstallState,
                    onStartInstall = viewModel::prepareDesktopInstall,
                    onConfirmInstall = viewModel::confirmDesktopInstall,
                    onCancelInstall = viewModel::dismissDesktopInstall,
                    onDismissInstall = viewModel::dismissDesktopInstall
                )
            }
        }

        val platformRows = capabilityRows.filter { row ->
            features.none { feature -> feature.id == row.capability.featureId }
        }
        if (platformRows.isNotEmpty()) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.workspace_permissions_platform_title),
                style = HavenType.section,
                color = HavenTheme.colors.muted,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            HCard(tight = true) {
                platformRows.forEachIndexed { index, row ->
                    if (index > 0) HHairline()
                    CapabilityPolicyRow(
                        row = row,
                        detailLines = platformDetailLines(
                            row = row,
                            legacy = effectiveResolution.isLegacy
                        )
                    )
                }
            }
        }
    }
}

private fun NotificationPermissionUiState.toAuthorizationState(): AuthorizationState =
    when (this) {
        NotificationPermissionUiState.NOT_REQUIRED -> AuthorizationState.NOT_REQUIRED
        NotificationPermissionUiState.GRANTED -> AuthorizationState.GRANTED
        NotificationPermissionUiState.NOT_GRANTED -> AuthorizationState.NOT_GRANTED
        NotificationPermissionUiState.DENIED -> AuthorizationState.DENIED
    }

private fun MicrophonePermissionUiState.toAuthorizationState(): AuthorizationState =
    when (this) {
        MicrophonePermissionUiState.GRANTED -> AuthorizationState.GRANTED
        MicrophonePermissionUiState.NOT_GRANTED -> AuthorizationState.NOT_GRANTED
        MicrophonePermissionUiState.DENIED -> AuthorizationState.DENIED
    }

// ── Permissions & Integrations cards ───────────────────────────────────────

@Composable
private fun ProfileSummaryCard(
    resolution: ProfileResolutionResult,
    restartVisible: Boolean
) {
    val h = HavenTheme.colors
    HCard(tight = true) {
        Column(modifier = Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.workspace_permissions_profile),
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.weight(1f)
                )
                if (resolution.isLegacy) {
                    HBadge(
                        label = stringResource(R.string.workspace_permissions_legacy),
                        kind = HavenBadgeKind.PRIMARY
                    )
                } else if (resolution.customized) {
                    HBadge(
                        label = stringResource(R.string.workspace_permissions_custom),
                        kind = HavenBadgeKind.PRIMARY
                    )
                }
            }
            Text(
                text = stringResource(profileTitleRes(resolution.profile)),
                style = HavenType.rowTitle,
                color = h.text,
                modifier = Modifier.padding(top = 6.dp)
            )
            Text(
                text = stringResource(profileDescriptionRes(resolution.profile)),
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 3.dp)
            )
            if (resolution.isLegacy) {
                Text(
                    text = stringResource(R.string.workspace_permissions_legacy_note),
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 8.dp)
                )
            } else if (resolution.customized) {
                Text(
                    text = stringResource(R.string.workspace_permissions_custom_note),
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            if (restartVisible) {
                Text(
                    text = stringResource(R.string.workspace_permissions_restart_note),
                    style = HavenType.desc,
                    color = h.amber,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun ToggleErrorCard(error: FeatureToggleError, onDismiss: () -> Unit) {
    val message = when (error) {
        FeatureToggleError.NOT_TOGGLEABLE ->
            stringResource(R.string.workspace_permissions_toggle_error_not_supported)
        FeatureToggleError.PERSISTENCE_FAILED ->
            stringResource(R.string.workspace_permissions_toggle_error_persist)
    }
    HCard(tight = true) {
        Row(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = message,
                style = HavenType.desc,
                color = HavenTheme.colors.red,
                modifier = Modifier.weight(1f)
            )
            HButton(
                label = stringResource(R.string.workspace_permissions_dismiss),
                onClick = onDismiss,
                variant = HavenButtonVariant.GHOST,
                size = HavenButtonSize.SMALL
            )
        }
    }
}

@Composable
private fun NotificationPermissionCard(
    state: NotificationPermissionUiState,
    onGrant: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val h = HavenTheme.colors
    HCard(tight = true) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = stringResource(R.string.workspace_permissions_notification_permission_title),
                style = HavenType.rowTitle,
                color = h.text
            )
            Text(
                text = stringResource(
                    if (state == NotificationPermissionUiState.DENIED) {
                        R.string.workspace_permissions_notification_permission_denied
                    } else {
                        R.string.workspace_permissions_notification_permission_waiting
                    }
                ),
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(modifier = Modifier.height(10.dp))
            HButton(
                label = stringResource(
                    if (state == NotificationPermissionUiState.DENIED) {
                        R.string.workspace_permissions_open_notification_settings
                    } else {
                        R.string.workspace_permissions_grant_notifications
                    }
                ),
                onClick = if (state == NotificationPermissionUiState.DENIED) {
                    onOpenSettings
                } else {
                    onGrant
                },
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL
            )
        }
    }
}

@Composable
private fun MicrophonePermissionCard(
    state: MicrophonePermissionUiState,
    onGrant: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val h = HavenTheme.colors
    HCard(tight = true) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = stringResource(R.string.workspace_permissions_microphone_permission_title),
                style = HavenType.rowTitle,
                color = h.text
            )
            Text(
                text = stringResource(
                    if (state == MicrophonePermissionUiState.DENIED) {
                        R.string.workspace_permissions_microphone_permission_denied
                    } else {
                        R.string.workspace_permissions_microphone_permission_waiting
                    }
                ),
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(modifier = Modifier.height(10.dp))
            HButton(
                label = stringResource(
                    if (state == MicrophonePermissionUiState.DENIED) {
                        R.string.workspace_permissions_open_microphone_settings
                    } else {
                        R.string.workspace_permissions_grant_microphone
                    }
                ),
                onClick = if (state == MicrophonePermissionUiState.DENIED) {
                    onOpenSettings
                } else {
                    onGrant
                },
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL
            )
        }
    }
}

@Composable
private fun DiagnosticsCard(
    accessMessages: List<String>,
    launchDiagnostics: List<LaunchDiagnosticRef>
) {
    val h = HavenTheme.colors
    HCard(tight = true) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = stringResource(R.string.workspace_permissions_diagnostics_title),
                style = HavenType.rowTitle,
                color = h.text
            )
            accessMessages.forEach { message ->
                Text(
                    text = "• $message",
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
            launchDiagnostics.forEach { ref ->
                val suffix = ref.bindIndex?.let {
                    " " + stringResource(R.string.workspace_permissions_diag_entry, it)
                }.orEmpty()
                Text(
                    text = "• " + stringResource(launchDiagnosticMessageRes(ref.code)) + suffix,
                    style = HavenType.desc,
                    color = h.text2,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun CapabilityPolicyRow(
    row: CapabilityRowModel,
    detailLines: List<FeatureDetailLine>
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = HavenDim.rowMin)
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .semantics(mergeDescendants = true) {
                stateDescription = detailLines.joinToString(". ") { it.text }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        HRic(iconRes = capabilityIcon(row.capability))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(capabilityTitleRes(row.capability)),
                style = HavenType.rowTitle,
                color = h.text
            )
            Text(
                text = stringResource(capabilityDescriptionRes(row.capability)),
                style = HavenType.desc,
                color = h.text2,
                modifier = Modifier.padding(top = 3.dp)
            )
            detailLines.forEach { line ->
                Text(
                    text = line.text,
                    style = HavenType.desc,
                    color = when (line.tone) {
                        FeatureDetailTone.NORMAL -> h.text2
                        FeatureDetailTone.GOOD -> h.primary
                        FeatureDetailTone.WARNING -> h.amber
                        FeatureDetailTone.ERROR -> h.red
                    },
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
        }
    }
}

// ── Row details (typed state → localized lines) ────────────────────────────

@Composable
private fun capabilityDetailLines(
    row: CapabilityRowModel,
    legacy: Boolean,
    permission: NotificationPermissionUiState,
    microphonePermission: MicrophonePermissionUiState
): List<FeatureDetailLine> = buildList {
    if (legacy) {
        add(FeatureDetailLine(stringResource(R.string.workspace_permissions_legacy_row)))
    } else {
        row.profileDefault?.let { default ->
            add(
                FeatureDetailLine(
                    stringResource(
                        if (default) {
                            R.string.workspace_permissions_profile_default_on
                        } else {
                            R.string.workspace_permissions_profile_default_off
                        }
                    )
                )
            )
        }
        if (row.hasOverride) {
            add(
                FeatureDetailLine(
                    stringResource(
                        if (row.overrideValue == true) {
                            R.string.workspace_permissions_override_on
                        } else {
                            R.string.workspace_permissions_override_off
                        }
                    ),
                    FeatureDetailTone.GOOD
                )
            )
        }
    }
    if (row.capability == WorkspaceCapability.NOTIFICATIONS_OUT) {
        add(
            FeatureDetailLine(
                androidPermissionText(
                    row.androidAuthorization,
                    denied = permission == NotificationPermissionUiState.DENIED,
                    notRequired = permission == NotificationPermissionUiState.NOT_REQUIRED
                )
            )
        )
    } else if (row.capability == WorkspaceCapability.AUDIO_INPUT) {
        add(
            FeatureDetailLine(
                androidPermissionText(
                    row.androidAuthorization,
                    denied = microphonePermission == MicrophonePermissionUiState.DENIED
                )
            )
        )
    }
    add(
        FeatureDetailLine(
            text = capabilityStateLabel(row.state),
            tone = capabilityStateTone(row.state)
        )
    )
    reasonFor(row.state)?.let { reason ->
        add(FeatureDetailLine(reason, capabilityStateTone(row.state)))
    }
    if (row.restartRequired) {
        add(
            FeatureDetailLine(
                stringResource(R.string.workspace_permissions_restart_required),
                FeatureDetailTone.WARNING
            )
        )
    }
}

@Composable
private fun platformDetailLines(
    row: CapabilityRowModel,
    legacy: Boolean
): List<FeatureDetailLine> = buildList {
    if (legacy) {
        add(FeatureDetailLine(stringResource(R.string.workspace_permissions_legacy_row)))
    } else if (row.governance == CapabilityGovernance.PROFILE_POLICY) {
        add(FeatureDetailLine(stringResource(R.string.workspace_permissions_controlled_by_profile)))
    }
    add(
        FeatureDetailLine(
            text = capabilityStateLabel(row.state),
            tone = capabilityStateTone(row.state)
        )
    )
    reasonFor(row.state)?.let { reason ->
        add(FeatureDetailLine(reason, capabilityStateTone(row.state)))
    }
    if (row.support == CapabilitySupport.PARTIAL && row.state == CapabilityRowState.ENABLED) {
        add(FeatureDetailLine(stringResource(R.string.workspace_permissions_support_partial)))
    }
}

@Composable
private fun androidPermissionText(
    state: AuthorizationState,
    denied: Boolean = false,
    notRequired: Boolean = false
): String {
    val value = when {
        denied -> stringResource(R.string.workspace_permissions_android_denied)
        notRequired -> stringResource(R.string.workspace_permissions_android_not_required)
        state == AuthorizationState.GRANTED -> stringResource(
            R.string.workspace_permissions_android_granted
        )
        state == AuthorizationState.DENIED -> stringResource(
            R.string.workspace_permissions_android_denied
        )
        state == AuthorizationState.NOT_REQUIRED -> stringResource(
            R.string.workspace_permissions_android_not_required
        )
        else -> stringResource(R.string.workspace_permissions_android_not_granted)
    }
    return stringResource(R.string.workspace_permissions_android_permission_value, value)
}

@Composable
private fun capabilityStateLabel(state: CapabilityRowState): String = stringResource(
    when (state) {
        CapabilityRowState.ENABLED -> R.string.workspace_permissions_state_enabled
        CapabilityRowState.DISABLED_BY_USER -> R.string.workspace_permissions_state_disabled_by_user
        CapabilityRowState.DISABLED_BY_DEFAULT ->
            R.string.workspace_permissions_state_disabled_by_default
        CapabilityRowState.DENIED_BY_PROFILE -> R.string.workspace_permissions_state_denied_by_profile
        CapabilityRowState.WAITING_FOR_ANDROID_PERMISSION ->
            R.string.workspace_permissions_state_waiting_android
        CapabilityRowState.ANDROID_PERMISSION_DENIED ->
            R.string.workspace_permissions_state_android_denied
        CapabilityRowState.UNSUPPORTED -> R.string.workspace_permissions_state_unsupported
        CapabilityRowState.PLANNED -> R.string.workspace_permissions_state_planned
        CapabilityRowState.RUNTIME_DEGRADED -> R.string.workspace_permissions_state_degraded
        CapabilityRowState.RUNTIME_ERROR -> R.string.workspace_permissions_state_error
    }
)

private fun capabilityStateTone(state: CapabilityRowState): FeatureDetailTone = when (state) {
    CapabilityRowState.ENABLED -> FeatureDetailTone.GOOD
    CapabilityRowState.DISABLED_BY_USER,
    CapabilityRowState.DISABLED_BY_DEFAULT,
    CapabilityRowState.DENIED_BY_PROFILE,
    CapabilityRowState.WAITING_FOR_ANDROID_PERMISSION,
    CapabilityRowState.RUNTIME_DEGRADED -> FeatureDetailTone.WARNING
    CapabilityRowState.ANDROID_PERMISSION_DENIED,
    CapabilityRowState.RUNTIME_ERROR -> FeatureDetailTone.ERROR
    CapabilityRowState.UNSUPPORTED,
    CapabilityRowState.PLANNED -> FeatureDetailTone.NORMAL
}

@Composable
private fun reasonFor(state: CapabilityRowState): String? = when (state) {
    CapabilityRowState.DISABLED_BY_USER ->
        stringResource(R.string.workspace_permissions_reason_user_off)
    CapabilityRowState.DISABLED_BY_DEFAULT ->
        stringResource(R.string.workspace_permissions_reason_default_off)
    CapabilityRowState.DENIED_BY_PROFILE ->
        stringResource(R.string.workspace_permissions_reason_profile_denied)
    CapabilityRowState.UNSUPPORTED ->
        stringResource(R.string.workspace_permissions_reason_unsupported)
    CapabilityRowState.PLANNED ->
        stringResource(R.string.workspace_permissions_reason_planned)
    CapabilityRowState.WAITING_FOR_ANDROID_PERMISSION ->
        stringResource(R.string.workspace_permissions_reason_waiting)
    CapabilityRowState.ANDROID_PERMISSION_DENIED ->
        stringResource(R.string.workspace_permissions_reason_android_denied)
    CapabilityRowState.ENABLED,
    CapabilityRowState.RUNTIME_DEGRADED,
    CapabilityRowState.RUNTIME_ERROR -> null
}

@StringRes
private fun profileTitleRes(profile: WorkspaceAccessProfile): Int = when (profile) {
    WorkspaceAccessProfile.RESTRICTED -> R.string.install_access_profile_restricted_title
    WorkspaceAccessProfile.RECOMMENDED -> R.string.install_access_profile_recommended_title
    WorkspaceAccessProfile.EXTENDED -> R.string.install_access_profile_extended_title
    WorkspaceAccessProfile.LEGACY -> R.string.install_access_profile_legacy_title
}

@StringRes
private fun profileDescriptionRes(profile: WorkspaceAccessProfile): Int = when (profile) {
    WorkspaceAccessProfile.RESTRICTED -> R.string.install_access_profile_restricted_desc
    WorkspaceAccessProfile.RECOMMENDED -> R.string.install_access_profile_recommended_desc
    WorkspaceAccessProfile.EXTENDED -> R.string.install_access_profile_extended_desc
    WorkspaceAccessProfile.LEGACY -> R.string.install_access_profile_legacy_desc
}

@DrawableRes
private fun capabilityIcon(capability: WorkspaceCapability): Int = when (capability) {
    WorkspaceCapability.CUSTOM_BIND_MOUNTS -> R.drawable.ic_custom_folder
    WorkspaceCapability.NETWORK_HOST,
    WorkspaceCapability.BLUETOOTH_SCAN,
    WorkspaceCapability.BLUETOOTH_CONNECT,
    WorkspaceCapability.BLUETOOTH_ADVERTISE -> R.drawable.ic_custom_network
    WorkspaceCapability.BACKGROUND_SERVICES -> R.drawable.ic_custom_cpu
    WorkspaceCapability.AUDIO_INPUT -> R.drawable.ic_custom_microphone
    WorkspaceCapability.LOCATION -> R.drawable.ic_custom_location
    WorkspaceCapability.CAMERA -> R.drawable.ic_custom_camera
    WorkspaceCapability.USB -> R.drawable.ic_custom_usb
    else -> R.drawable.ic_custom_settings
}

@StringRes
private fun capabilityTitleRes(capability: WorkspaceCapability): Int = when (capability) {
    WorkspaceCapability.SHARED_STORAGE -> R.string.feature_storage_title
    WorkspaceCapability.CLIPBOARD -> R.string.feature_clipboard_title
    WorkspaceCapability.AUDIO_OUTPUT -> R.string.feature_audio_title
    WorkspaceCapability.NOTIFICATIONS_OUT -> R.string.feature_notifications_title
    WorkspaceCapability.OPEN_URL -> R.string.feature_open_url_title
    WorkspaceCapability.SSH_SERVER -> R.string.feature_ssh_title
    WorkspaceCapability.DESKTOP -> R.string.feature_desktop_title
    WorkspaceCapability.GPU_ACCELERATION -> R.string.feature_gpu_title
    WorkspaceCapability.NETWORK_HOST -> R.string.capability_network_host_title
    WorkspaceCapability.CUSTOM_BIND_MOUNTS -> R.string.capability_custom_bind_mounts_title
    WorkspaceCapability.ROOT_EMULATION -> R.string.capability_root_emulation_title
    WorkspaceCapability.BACKGROUND_SERVICES -> R.string.capability_background_services_title
    WorkspaceCapability.AUDIO_INPUT -> R.string.capability_audio_input_title
    WorkspaceCapability.BLUETOOTH_SCAN -> R.string.capability_bluetooth_scan_title
    WorkspaceCapability.BLUETOOTH_CONNECT -> R.string.capability_bluetooth_connect_title
    WorkspaceCapability.BLUETOOTH_ADVERTISE -> R.string.capability_bluetooth_advertise_title
    WorkspaceCapability.LOCATION -> R.string.capability_location_title
    WorkspaceCapability.CAMERA -> R.string.capability_camera_title
    WorkspaceCapability.USB -> R.string.capability_usb_title
}

@StringRes
private fun capabilityDescriptionRes(capability: WorkspaceCapability): Int = when (capability) {
    WorkspaceCapability.SHARED_STORAGE -> R.string.feature_storage_desc
    WorkspaceCapability.CLIPBOARD -> R.string.feature_clipboard_desc
    WorkspaceCapability.AUDIO_OUTPUT -> R.string.feature_audio_desc
    WorkspaceCapability.NOTIFICATIONS_OUT -> R.string.feature_notifications_desc
    WorkspaceCapability.OPEN_URL -> R.string.feature_open_url_desc
    WorkspaceCapability.SSH_SERVER -> R.string.feature_ssh_desc
    WorkspaceCapability.DESKTOP -> R.string.feature_desktop_desc
    WorkspaceCapability.GPU_ACCELERATION -> R.string.feature_gpu_desc
    WorkspaceCapability.NETWORK_HOST -> R.string.capability_network_host_desc
    WorkspaceCapability.CUSTOM_BIND_MOUNTS -> R.string.capability_custom_bind_mounts_desc
    WorkspaceCapability.ROOT_EMULATION -> R.string.capability_root_emulation_desc
    WorkspaceCapability.BACKGROUND_SERVICES -> R.string.capability_background_services_desc
    WorkspaceCapability.AUDIO_INPUT -> R.string.capability_audio_input_desc
    WorkspaceCapability.BLUETOOTH_SCAN -> R.string.capability_bluetooth_scan_desc
    WorkspaceCapability.BLUETOOTH_CONNECT -> R.string.capability_bluetooth_connect_desc
    WorkspaceCapability.BLUETOOTH_ADVERTISE -> R.string.capability_bluetooth_advertise_desc
    WorkspaceCapability.LOCATION -> R.string.capability_location_desc
    WorkspaceCapability.CAMERA -> R.string.capability_camera_desc
    WorkspaceCapability.USB -> R.string.capability_usb_desc
}

/** The collapsed one-liner for a configurable row. */
@Composable
private fun summaryText(summary: FeatureConfig.Summary): String = when (summary) {
    is FeatureConfig.Summary.Port ->
        stringResource(R.string.feature_settings_ssh_port_summary, summary.port)
    FeatureConfig.Summary.AllAliases ->
        stringResource(R.string.feature_settings_clipboard_all, FeatureSettings.ALL_ALIAS_NAMES.size)
    FeatureConfig.Summary.NoAliases ->
        stringResource(R.string.feature_settings_clipboard_none)
    is FeatureConfig.Summary.SomeAliases ->
        stringResource(R.string.feature_settings_clipboard_some, summary.selected, summary.total)
    is FeatureConfig.Summary.DesktopMode -> desktopModeSummary(summary.mode)
}

/** Desktop Modes: the collapsed mode line on the Desktop row. */
@Composable
private fun desktopModeSummary(mode: DesktopRunMode): String = when (mode) {
    DesktopRunMode.VNC ->
        stringResource(R.string.feature_settings_desktop_summary_vnc)
    DesktopRunMode.WEBVIEW ->
        stringResource(R.string.feature_settings_desktop_summary_webview)
}

/**
 * The user-facing status line for the SSH row, or null when there is nothing
 * worth saying (the daemon is off and the toggle agrees).
 */
@Composable
private fun sshStatusText(state: SshFeatureState): String? = when (state) {
    is SshFeatureState.Disabled -> null
    is SshFeatureState.Unavailable -> stringResource(R.string.feature_ssh_unavailable)
    is SshFeatureState.Probing -> stringResource(R.string.feature_ssh_probing)
    is SshFeatureState.Installing -> stringResource(R.string.feature_ssh_installing, state.packageManagerKey)
    is SshFeatureState.Starting -> stringResource(R.string.feature_ssh_starting)
    is SshFeatureState.Running -> stringResource(R.string.feature_ssh_running, state.port)
    is SshFeatureState.Failed -> state.reason
}

/**
 * the status line for the Notifications row. `Active` says so
 * explicitly (this feature is on by default, so silent success would leave the
 * user unsure whether `notify-send` is bridged at all), and `Blocked` explains
 * the Android-permission case rather than looking broken.
 */
@Composable
private fun notificationStatusText(state: NotificationFeatureState): String? = when (state) {
    is NotificationFeatureState.Disabled -> null
    is NotificationFeatureState.Unavailable -> stringResource(R.string.feature_notifications_unavailable)
    is NotificationFeatureState.Active -> stringResource(R.string.feature_notifications_active)
    is NotificationFeatureState.Blocked -> stringResource(R.string.feature_notifications_blocked)
    is NotificationFeatureState.Failed -> state.reason
}

/**
 * the status line for the Clipboard row.
 *
 * `Active` names the commands that were actually provided, because the alias set
 * varies per workspace (a name already taken by a real tool is deliberately not
 * shadowed) and the canonical `linexa-clip-copy`/`-paste` alone are not what a
 * user would think to type. With no aliases at all it still says the bridge is up
 * and names the canonical pair.
 */
@Composable
private fun clipboardStatusText(state: ClipboardFeatureState): String? = when (state) {
    is ClipboardFeatureState.Disabled -> null
    is ClipboardFeatureState.Unavailable -> stringResource(R.string.feature_clipboard_unavailable)
    is ClipboardFeatureState.Active ->
        if (state.aliases.isEmpty()) {
            stringResource(R.string.feature_clipboard_active)
        } else {
            stringResource(R.string.feature_clipboard_active_aliases, state.aliases.joinToString(", "))
        }
    is ClipboardFeatureState.Failed -> state.reason
}

/**
 * the status line for the Audio row.
 *
 * `Active` names the routes actually wired, because they vary per workspace (a
 * PulseAudio sink is only added when a server is already running, and it never
 * installs one). The two non-failure states each get their own line: `Unsupported`
 * is the device refusing a playback stream, `Conflict` is the workspace's own ALSA
 * configuration being left in place — the user can fix the latter and cannot fix
 * the former, so collapsing them into one message would be unhelpful.
 */
@Composable
private fun audioStatusText(state: AudioFeatureState): String? = when (state) {
    is AudioFeatureState.Disabled -> null
    is AudioFeatureState.Unavailable -> stringResource(R.string.feature_audio_unavailable)
    is AudioFeatureState.Unsupported -> stringResource(R.string.feature_audio_unsupported)
    is AudioFeatureState.Conflict -> stringResource(R.string.feature_audio_conflict)
    is AudioFeatureState.Active ->
        if (state.mechanisms.isEmpty()) {
            stringResource(R.string.feature_audio_active)
        } else {
            stringResource(R.string.feature_audio_active_via, state.mechanisms.joinToString(", "))
        }
    is AudioFeatureState.Failed -> state.reason
}

/**
 * Microphone: the status line mirrors the audio-output row — `Active` names
 * the routes actually wired, `Unsupported` is the device refusing capture,
 * `Conflict` is the workspace's own ALSA setup being left alone, and the
 * permission state is called out explicitly instead of looking like a failure.
 */
@Composable
private fun micStatusText(state: MicFeatureState): String? = when (state) {
    is MicFeatureState.Disabled -> null
    is MicFeatureState.Unavailable -> stringResource(R.string.feature_mic_unavailable)
    is MicFeatureState.PermissionDenied ->
        stringResource(R.string.feature_mic_permission_denied)
    is MicFeatureState.Unsupported -> stringResource(R.string.feature_mic_unsupported)
    is MicFeatureState.Conflict -> stringResource(R.string.feature_mic_conflict)
    is MicFeatureState.Active ->
        if (state.mechanisms.isEmpty()) {
            stringResource(R.string.feature_mic_active)
        } else {
            stringResource(R.string.feature_mic_active_via, state.mechanisms.joinToString(", "))
        }
    is MicFeatureState.Failed -> state.reason
}

/**
 * the status line for the Open Links row. `Active` says so explicitly
 * (this feature is on by default, so silent success would leave the user unsure
 * whether `xdg-open` is bridged at all), and `Failed` carries the host's own
 * reason so a shim that could not be installed is actionable.
 */
@Composable
private fun openUrlStatusText(state: OpenUrlFeatureState): String? = when (state) {
    is OpenUrlFeatureState.Disabled -> null
    is OpenUrlFeatureState.Unavailable -> stringResource(R.string.feature_open_url_unavailable)
    is OpenUrlFeatureState.Active -> stringResource(R.string.feature_open_url_active)
    is OpenUrlFeatureState.Failed -> state.reason
}

/** Whether a spinner belongs next to the switch. */
private fun SshFeatureState.isInProgress(): Boolean =
    this is SshFeatureState.Probing ||
        this is SshFeatureState.Installing ||
        this is SshFeatureState.Starting
