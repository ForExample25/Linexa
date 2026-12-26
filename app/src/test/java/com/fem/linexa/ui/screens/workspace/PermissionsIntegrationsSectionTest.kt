package com.fem.linexa.ui.screens.workspace

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.fem.linexa.R
import com.fem.linexa.data.WorkspaceContent
import com.fem.linexa.domain.runtime.FEATURE_DESKTOP
import com.fem.linexa.domain.workspace.access.NoAndroidGates
import com.fem.linexa.domain.workspace.access.ProfileResolutionResult
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.domain.workspace.access.WorkspaceAccessState
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import com.fem.linexa.service.runtime.features.FeatureSettings
import com.fem.linexa.ui.theme.LinexaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * the Permissions & Integrations section inside Workspace > Features.
 *
 * Composes the real tab against the real resolver for each profile and against
 * real runtime/permission inputs. The assertions are on what a user can read:
 * the profile, the typed state, the policy lines, and the absence of switches
 * where no switch is honest.
 *
 * [ConscryptMode.Mode.OFF]: Robolectric's Conscrypt provider has no
 * linux-aarch64 native library in this environment; Compose tests need no TLS.
 */
@RunWith(AndroidJUnit4::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [34], application = Application::class, qualifiers = "en")
class PermissionsIntegrationsSectionTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val testMain = UnconfinedTestDispatcher()
    private val createdScopes = mutableListOf<Job>()

    private val lifecycleOwner: LifecycleOwner = object : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }
        override val lifecycle: Lifecycle get() = registry
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testMain)
    }

    @After
    fun tearDown() {
        runBlocking { createdScopes.forEach { it.cancelAndJoin() } }
        Dispatchers.resetMain()
    }

    private fun viewModel(): FeaturesViewModel =
        FeaturesTabCrashReproTestHarness.realFeaturesViewModel()
            .also { createdScopes += it.viewModelScope.coroutineContext[Job]!! }

    private fun resolution(
        profile: WorkspaceAccessProfile,
        toggles: Map<String, Boolean> = emptyMap()
    ): ProfileResolutionResult = WorkspaceAccessPolicy.resolve(
        access = WorkspaceAccessState(profile = profile),
        featureToggles = toggles,
        builtinDefaults = WorkspaceContent.builtinFeatureDefaults,
        androidState = NoAndroidGates
    )

    @Composable
    private fun FeatureContent(
        featuresViewModel: FeaturesViewModel,
        resolution: ProfileResolutionResult,
        error: FeatureToggleError?,
        restart: Set<WorkspaceCapability>,
        runtimeRunning: Boolean,
        launchPolicyDegraded: String?,
        onToggle: (String, Boolean) -> Unit,
        onClearError: () -> Unit,
        onPermissionChanged: () -> Unit
    ) {
        CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
            LinexaTheme(darkTheme = true) {
                // The real tab lives inside WorkspaceScreen's vertical scroll.
                // Mirrored here for two reasons: the plain Column needs a
                // bounded height, and a switch below the viewport must be
                // scrolled to before it can be tapped.
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    FeaturesTab(
                        features = WorkspaceContent.builtinFeatures,
                        toggles = resolution.effectiveToggles,
                        onToggleChange = onToggle,
                        settings = FeatureSettings(),
                        onSettingsChange = {},
                        workspaceId = "ws-phase4",
                        binder = null,
                        resolution = resolution,
                        runtimeRunning = runtimeRunning,
                        featureToggleError = error,
                        restartRequired = restart,
                        launchPolicyDegraded = launchPolicyDegraded,
                        onClearFeatureToggleError = onClearError,
                        onNotificationPermissionChanged = onPermissionChanged,
                        viewModel = featuresViewModel
                    )
                }
            }
        }
    }

    private fun setContent(
        resolution: ProfileResolutionResult,
        error: FeatureToggleError? = null,
        restart: Set<WorkspaceCapability> = emptySet(),
        runtimeRunning: Boolean = false,
        launchPolicyDegraded: String? = null,
        onToggle: (String, Boolean) -> Unit = { _, _ -> },
        onClearError: () -> Unit = {},
        onPermissionChanged: () -> Unit = {}
    ) {
        val featuresViewModel = viewModel()
        composeRule.setContent {
            FeatureContent(
                featuresViewModel = featuresViewModel,
                resolution = resolution,
                error = error,
                restart = restart,
                runtimeRunning = runtimeRunning,
                launchPolicyDegraded = launchPolicyDegraded,
                onToggle = onToggle,
                onClearError = onClearError,
                onPermissionChanged = onPermissionChanged
            )
        }
        composeRule.waitForIdle()
    }

    @Test
    fun theSectionIsInsideTheFeaturesTabAndNamesTheProfile() {
        setContent(resolution(WorkspaceAccessProfile.RECOMMENDED))
        composeRule.onNodeWithText("Permissions & Integrations").assertExists()
        composeRule.onNodeWithText("Recommended").assertExists()
        composeRule.onNodeWithText("Workspace profile").assertExists()
    }

    @Test
    fun legacyWorkspaceExplainsThatItKeepsHistoricalSettings() {
        setContent(resolution(WorkspaceAccessProfile.LEGACY))
        // Both the profile row and the badge legitimately read "Legacy".
        composeRule.onAllNodesWithText("Legacy").fetchSemanticsNodes().let { nodes ->
            assertTrue("the Legacy profile must be named", nodes.isNotEmpty())
        }
        composeRule.onAllNodesWithText(
            "This workspace was created before profiles.",
            substring = true
        ).fetchSemanticsNodes().let { nodes ->
            assertTrue("the Legacy note must be visible", nodes.isNotEmpty())
        }
        composeRule.onAllNodesWithText(
            "Uses the workspace's historical setting.",
            substring = true
        ).fetchSemanticsNodes().let { nodes ->
            assertTrue(
                "each Legacy row must say it uses the historical setting",
                nodes.isNotEmpty()
            )
        }
    }

    @Test
    fun restrictedProfileDeniesCustomBindsAndShowsNoBypassSwitch() {
        setContent(resolution(WorkspaceAccessProfile.RESTRICTED))
        composeRule.onAllNodesWithText("Custom bind mounts").fetchSemanticsNodes().let {
            assertTrue("custom binds must be listed as a platform capability", it.isNotEmpty())
        }
        composeRule.onAllNodesWithText("Denied by profile").fetchSemanticsNodes().let {
            assertTrue("the restricted profile denies custom binds", it.isNotEmpty())
        }
        assertTrue(
            composeRule.onAllNodesWithText("Controlled by the workspace profile")
                .fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun plannedCapabilitiesSayPlannedAndCarryNoSwitch() {
        setContent(resolution(WorkspaceAccessProfile.RECOMMENDED))
        composeRule.onAllNodesWithText("Bluetooth scanning").fetchSemanticsNodes().let {
            assertTrue("planned hardware is listed so the state is honest", it.isNotEmpty())
        }
        assertTrue(
            composeRule.onAllNodesWithText("Planned").fetchSemanticsNodes().isNotEmpty()
        )
        // Exactly one switch per real feature row — none for profile-policy,
        // informational or planned capabilities. Desktop is filtered out of
        // the toggle rows by FeaturesTab and rendered as its own card, so it
        // contributes no isToggleable() node here.
        assertEquals(
            WorkspaceContent.builtinFeatures.count { it.id != FEATURE_DESKTOP },
            composeRule.onAllNodes(isToggleable()).fetchSemanticsNodes().size
        )
    }

    @Test
    fun returningToTheForegroundRecomputesAndroidPermissionState() {
        var recomputations = 0
        setContent(
            resolution = resolution(WorkspaceAccessProfile.RECOMMENDED),
            onPermissionChanged = { recomputations++ }
        )
        val registry = lifecycleOwner.lifecycle as LifecycleRegistry
        composeRule.runOnIdle { registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE) }
        val beforeReturn = recomputations
        composeRule.runOnIdle { registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) }
        composeRule.waitForIdle()
        assertTrue(
            "returning from the permission dialog or system settings must rebuild the state",
            recomputations > beforeReturn
        )
    }

    @Test
    fun eachSwitchMeetsTheMinimumTouchTarget() {
        setContent(resolution(WorkspaceAccessProfile.RECOMMENDED))
        val minimum = with(composeRule.density) { 48.dp.roundToPx() }
        val switches = composeRule.onAllNodes(isToggleable()).fetchSemanticsNodes()
        assertEquals(
            "one switch per toggle row (Desktop renders as a card, not a row)",
            WorkspaceContent.builtinFeatures.count { it.id != FEATURE_DESKTOP },
            switches.size
        )
        switches.forEach { node ->
            assertTrue(
                "switch width ${node.size.width}px must reach the 48dp touch target",
                node.size.width >= minimum
            )
            assertTrue(
                "switch height ${node.size.height}px must reach the 48dp touch target",
                node.size.height >= minimum
            )
        }
    }

    @Test
    fun togglingAFeatureRowCallsThePersistedIntentCallback() {
        val events = mutableListOf<Pair<String, Boolean>>()
        setContent(
            resolution = resolution(WorkspaceAccessProfile.RECOMMENDED),
            onToggle = { id, enabled -> events += id to enabled }
        )
        // Toggle-row order (Desktop is excluded): audio, mic, clipboard, ssh,
        // notifications, open-url, storage, gpu. Index 3 is ssh.
        composeRule.onAllNodes(isToggleable())[3].performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("ssh" to true), events)
    }

    @Test
    fun openingTheFeaturesTabDoesNotRequestNotificationPermission() {
        setContent(resolution(WorkspaceAccessProfile.RECOMMENDED))
        assertNull(
            "merely opening the tab must not launch the system permission dialog",
            shadowOf(composeRule.activity).lastRequestedPermission
        )
    }

    @Test
    fun explicitAllowNotificationsRequestsThePermission() {
        setContent(resolution(WorkspaceAccessProfile.RECOMMENDED))
        composeRule.onNodeWithText("Allow notifications").performScrollTo().performClick()
        composeRule.waitForIdle()
        val request = shadowOf(composeRule.activity).lastRequestedPermission
        assertEquals(
            "the explicit button must request exactly POST_NOTIFICATIONS",
            listOf(Manifest.permission.POST_NOTIFICATIONS),
            request?.requestedPermissions?.toList()
        )
    }

    @Test
    fun aRequestedDismissalSurvivesRecreationAndRepeatedRefreshesDoNotRelaunch() {
        val featuresViewModel = viewModel()
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            FeatureContent(
                featuresViewModel = featuresViewModel,
                resolution = resolution(WorkspaceAccessProfile.RECOMMENDED),
                error = null,
                restart = emptySet(),
                runtimeRunning = false,
                launchPolicyDegraded = null,
                onToggle = { _, _ -> },
                onClearError = {},
                onPermissionChanged = {}
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Allow notifications").performScrollTo().performClick()
        composeRule.waitForIdle()

        // Deliver the denial the system dialog would produce. With no rationale
        // left, the UI must classify it as permanently denied and offer Settings.
        val request = requireNotNull(shadowOf(composeRule.activity).lastRequestedPermission)
        composeRule.runOnUiThread {
            composeRule.activity.onRequestPermissionsResult(
                request.requestCode,
                request.requestedPermissions,
                intArrayOf(PackageManager.PERMISSION_DENIED)
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Open notification settings").assertExists()

        // A configuration change re-creates the composition. The "already asked"
        // fact is saveable, so a permanent denial must not regress to "not yet
        // asked" (which would render a dialog that the system will not show).
        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Open notification settings").assertExists()

        // A lifecycle refresh (return from settings, resume) must recompute the
        // state, not re-launch the dialog behind the user's back.
        val registry = lifecycleOwner.lifecycle as LifecycleRegistry
        composeRule.runOnIdle { registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE) }
        composeRule.runOnIdle { registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) }
        composeRule.waitForIdle()
        assertSame(
            "refreshes must not issue a second permission request",
            request,
            shadowOf(composeRule.activity).lastRequestedPermission
        )

        // A permanent denial still has a route: the offered action opens the
        // app's notification settings, the only place that denial can be undone.
        composeRule.onNodeWithText("Open notification settings")
            .performScrollTo()
            .performClick()
        assertEquals(
            Settings.ACTION_APP_NOTIFICATION_SETTINGS,
            shadowOf(composeRule.activity).nextStartedActivity?.action
        )
    }

    @Test
    fun switchesCarryRoleAccessibleNameAndStateDescription() {
        setContent(resolution(WorkspaceAccessProfile.RECOMMENDED))
        val storage = composeRule.onNode(
            hasContentDescription("Shared Storage") and isToggleable()
        )
        storage.assertExists()
        // TalkBack/switch access must hear a switch with the row's own name and
        // the typed state — not an unnamed "on/off" control.
        storage.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        storage.assert(hasContentDescription("Shared Storage"))
        storage.assert(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription)
        )
    }

    @Test
    @Config(qualifiers = "fa-rTR-w320dp-h640dp")
    fun persianRtlAt320dpKeepsTheRowNamedAndTheSwitchReachable() {
        setContent(resolution(WorkspaceAccessProfile.RECOMMENDED))
        assertEquals(
            "the fa-IR qualifier must produce an RTL layout",
            View.LAYOUT_DIRECTION_RTL,
            composeRule.activity.resources.configuration.layoutDirection
        )
        val title = composeRule.activity.getString(R.string.feature_storage_title)
        // No English fallback at 320dp: the row renders the localized title.
        assertTrue(
            "the Persian title must be rendered at 320dp",
            composeRule.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty()
        )
        val toggle = composeRule.onNode(hasContentDescription(title) and isToggleable())
        toggle.performScrollTo().assertIsDisplayed()
        // The row is mirrored: the trailing switch sits at the inline end, which
        // in RTL is the left half of the row — proof the layout is not LTR-clamped.
        val bounds = toggle.fetchSemanticsNode().boundsInRoot
        val screenWidth = composeRule.activity.resources.displayMetrics.widthPixels.toFloat()
        assertTrue(
            "RTL must mirror the row, but the switch centre is at x=${bounds.center.x} of $screenWidth",
            bounds.center.x < screenWidth / 2f
        )
    }

    @Test
    fun waitingForAndroidPermissionIsVisibleForNotifications() {
        setContent(resolution(WorkspaceAccessProfile.RECOMMENDED))
        composeRule.onAllNodesWithText("Notification permission").fetchSemanticsNodes().let {
            assertTrue("the explicit permission card must be offered", it.isNotEmpty())
        }
        assertTrue(
            composeRule.onAllNodesWithText("Allow notifications")
                .fetchSemanticsNodes().isNotEmpty()
        )
        assertTrue(
            composeRule.onAllNodesWithText("Waiting for Android permission")
                .fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun aFailedSaveShowsAnErrorAndDismisses() {
        var dismissed = false
        setContent(
            resolution = resolution(WorkspaceAccessProfile.RECOMMENDED),
            error = FeatureToggleError.PERSISTENCE_FAILED,
            onClearError = { dismissed = true }
        )
        composeRule.onNodeWithText("The change could not be saved. Nothing was applied.")
            .assertExists()
        composeRule.onNodeWithText("Dismiss").performClick()
        assertEquals(true, dismissed)
    }

    @Test
    fun restartRequirementIsStatedWithoutRestartingAnything() {
        setContent(
            resolution = resolution(WorkspaceAccessProfile.RECOMMENDED),
            restart = setOf(WorkspaceCapability.SHARED_STORAGE),
            runtimeRunning = true
        )
        composeRule.onAllNodesWithText("Restart required").fetchSemanticsNodes().let {
            assertTrue("the row must say the change is not live yet", it.isNotEmpty())
        }
        assertTrue(
            composeRule.onAllNodesWithText(
                "Linexa will not restart it automatically.",
                substring = true
            ).fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun launchDiagnosticsAreLocalizedAndNeverShowRawCodes() {
        setContent(
            resolution = resolution(WorkspaceAccessProfile.RECOMMENDED),
            launchPolicyDegraded = "BIND_DENIED_BY_PROFILE#3"
        )
        composeRule.onAllNodesWithText(
            "The profile does not allow custom bind mounts.",
            substring = true
        ).fetchSemanticsNodes().let {
            assertTrue("the typed code must be explained", it.isNotEmpty())
        }
        composeRule.onAllNodesWithText("BIND_DENIED_BY_PROFILE#3").fetchSemanticsNodes().let {
            assertTrue("raw diagnostic detail must never be rendered", it.isEmpty())
        }
    }

    @Test
    fun profileExplanationDistinguishesUserChoiceFromProfileDefault() {
        setContent(
            resolution = resolution(
                WorkspaceAccessProfile.RECOMMENDED,
                toggles = mapOf("storage" to false)
            )
        )
        assertTrue(
            composeRule.onAllNodesWithText("Profile default: on")
                .fetchSemanticsNodes().isNotEmpty()
        )
        assertTrue(
            composeRule.onAllNodesWithText("Your choice: off")
                .fetchSemanticsNodes().isNotEmpty()
        )
    }
}
