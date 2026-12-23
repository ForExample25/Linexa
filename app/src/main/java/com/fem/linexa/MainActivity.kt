package com.fem.linexa

import com.fem.linexa.ui.components.haven.CommandHost
import com.fem.linexa.ui.components.haven.CommandPaletteViewModel
import com.fem.linexa.ui.components.haven.LocalCommandHost
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.fem.linexa.core.i18n.AppLayoutDirection
import com.fem.linexa.core.i18n.AppLocale
import com.fem.linexa.navigation.AppNavGraph
import com.fem.linexa.navigation.Routes
import com.fem.linexa.navigation.TerminalDeepLinkBus
import com.fem.linexa.service.runtime.HostForegroundState
import com.fem.linexa.service.runtime.RuntimeNotificationContent
import com.fem.linexa.ui.screens.intro.IntroPath
import com.fem.linexa.ui.screens.intro.IntroScreen
import com.fem.linexa.ui.screens.intro.IntroViewModel
import com.fem.linexa.ui.settings.AppSettingsState
import com.fem.linexa.ui.settings.rememberAppSettingsState
import com.fem.linexa.ui.theme.LinexaTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    /**
     * reports window focus to the process-wide signal. The clipboard
     * bridge may only read on API 29+ while the window actually has focus; app
     * visibility alone (STARTED) is not enough when a system dialog or another
     * window owns focus.
     */
    @Inject lateinit var hostForegroundState: HostForegroundState

    /**
     * hoisted NavHostController so the foreground notification's
     * Open action (a deep link to `workspace/{id}`) can navigate even when the
     * activity is already on screen (onNewIntent) or is being cold-started by
     * the notification (onCreate → LaunchedEffect).
     */
    private var navController: NavHostController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 2026-08-29 (UX optimization, Issues 2+3): the launch deep link is now
        // delivered by nav-compose's own graph-setup handling (the workspace
        // destination declares `navDeepLink` patterns, and NavController
        // consumes the launch intent when the graph is set — DURING
        // composition, before the first frame). The previous manual
        // `handleDeepLink` in onControllerReady ran in a LaunchedEffect —
        // AFTER the first frame — so cold-start delivery happened TWICE: the
        // built-in pass navigated to the workspace, then the manual pass
        // popped and recreated the workspace entry (the Phase-6b destroy
        // path), flashing the placeholder and reloading the terminal. The
        // manual call is gone; onNewIntent still pre-empts nav-compose for
        // the warm same-workspace path via TerminalDeepLinkBus.
        //
        // 2026-08-30 (Issue 4 — no theme/background flash on a notification
        // cold start): the previous "paint the window background dark for
        // this launch" patch is REMOVED. It hardcoded a terminal-ish black
        // (#0A0E0F) over the theme's real window background, so a light-Haven
        // device cold-started by the notification drew a full black frame
        // before the first Compose frame — precisely the black flash the
        // brief forbids, and it also leaked the terminal's visual language
        // into app-owned chrome. The theme's own `android:windowBackground`
        // (Haven bg, light or dark per values-night) is the correct, theme-
        // owned pre-frame surface for every launch, deep link or not; the
        // terminal screen itself sits below the app chrome and paints its own
        // terminal-owned background inside its content region only.
        setContent {
            LinexaApp(
                navController = rememberNavController(),
                onControllerReady = { controller ->
                    navController = controller
                }
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        hostForegroundState.onWindowFocusChanged(hasFocus)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        //  bug-fix: if the deep link targets the workspace the user
        // is already on, deliver the terminal-id retarget through the bus
        // instead of through NavController.handleDeepLink. nav-compose 2.7.7
        // would otherwise pop the existing workspace back-stack entry (whose
        // args lack `?terminalId=…`) in favour of a new one with the arg,
        // destroying and recreating the WorkspaceNavGraph composable — a
        // full terminal reload (placeholder → re-attach) plus back-stack
        // churn for what must be an in-place retarget. (At the time of the
        // original fix it also fired RuntimeViewModel.onCleared → ACTION_STOP,
        // closing every terminal; onCleared no longer stops the runtime, but
        // the recreate/flash half of the defect is what the bus still owns.)
        // The bus lets the existing WorkspaceNavGraph retarget its overlay in
        // place, and its consumer turns an already-on-target request into a
        // pure no-op (Issues 6+7, 2026-08-30).
        val controller = navController
        val data = intent.data
        if (controller != null && data != null && isLinexaWorkspaceDeepLink(data)) {
            val deepWorkspaceId = parseWorkspaceId(data)
            val deepTerminalId = data.getQueryParameter("terminalId")
            val currentDestination = controller.currentDestination
            val currentRoute = currentDestination?.route
            // Routes.WORKSPACE == "workspace/{workspaceId}?terminalId={terminalId}&open={open}"
            val isOnWorkspace = currentRoute != null &&
                currentRoute.startsWith("workspace/") &&
                currentRoute.contains("{workspaceId}")
            // Argument VALUES live on the back-stack entry (a Bundle);
            // NavDestination.arguments is only the route's argument SPECS
            // (Map<String, NavArgument>) — reading .getString off it never
            // compiled.
            val currentWorkspaceId = controller.currentBackStackEntry
                ?.arguments?.getString("workspaceId")
            if (isOnWorkspace && deepWorkspaceId != null && currentWorkspaceId == deepWorkspaceId) {
                TerminalDeepLinkBus.emit(deepWorkspaceId, deepTerminalId)
                return
            }
        }
        if (intent.data != null) {
            navController?.handleDeepLink(intent)
        }
    }

    /**
     * `linexa://workspace/{id}[?terminalId={tid}]` — the deep-link shape
     * `RuntimeNotificationContent.openDeepLink` produces. Anything else is
     * not the notification's Open action and goes through the default path.
     */
    private fun isLinexaWorkspaceDeepLink(data: Uri): Boolean {
        if (data.scheme != RuntimeNotificationContent.DEEP_LINK_SCHEME) return false
        val host = data.host ?: return false
        if (host != "workspace") return false
        // Path segments: ["workspace", "{id}"] for `linexa://workspace/abc`.
        val segments = data.pathSegments
        return segments.size >= 2 && segments[0] == "workspace"
    }

    /** Extracts the `{workspaceId}` segment from `linexa://workspace/{id}`. */
    private fun parseWorkspaceId(data: Uri): String? {
        val segments = data.pathSegments
        return if (segments.size >= 2) segments[1] else null
    }
}

@Composable
fun LinexaApp(
    navController: NavHostController,
    onControllerReady: (NavHostController) -> Unit = {},
    /**
     * one app-scoped settings holder, resolved once for the whole
     * composition. `MainActivity` used to build `AppThemeViewModel` and
     * `AppLocaleViewModel` here while the Settings screen and every terminal
     * panel built their own observers for the same keys.
     */
    appSettings: AppSettingsState = rememberAppSettingsState()
) {
    // First-run Intro. The ViewModel has already made the show/hide decision
    // synchronously (no persisted flag means the user has not seen it), so this
    // overlay covers Home from the very first frame rather than flashing the
    // list underneath. The chosen path survives until Home has opened the
    // matching Add-workspace pane; the Intro itself never owns navigation.
    val introViewModel: IntroViewModel = hiltViewModel()
    val introVisible by introViewModel.visible.collectAsState()
    var pendingIntroPath by remember { mutableStateOf<IntroPath?>(null) }

    // Register the hoisted controller once the graph is composed, so deep links
    // (notification Open) can reach it.
    LaunchedEffect(navController) {
        onControllerReady(navController)
    }

    // UI/UX: the light/dark decision is made here, not inside LinexaTheme.
    // The persisted mode comes from the ViewModel (seeded synchronously, so the
    // first frame is already correct), and SYSTEM is resolved against
    // isSystemInDarkTheme() *in composition* so a device that flips to dark at
    // sunset flips the app with it rather than being frozen at whatever the system
    // reported when the ViewModel was constructed.
    //
    // UI/UX: same shape for the color-theme dimension — also seeded
    // synchronously, also collected here, also passed *explicitly* into
    // LinexaTheme. LinexaTheme's `colorTheme` parameter defaults to
    // ColorTheme.DEFAULT, so calling `LinexaTheme(darkTheme = darkTheme) { ... }`
    // would silently ignore the persisted selection. That is the defect
    // class again; SettingsWiringSourceTest pins it for all three axes.
    val themeMode by appSettings.themeMode.collectAsState()
    val darkTheme = themeMode.resolveDarkTheme(isSystemInDarkTheme())
    val colorTheme by appSettings.colorTheme.collectAsState()
    // Dual design system: the third appearance axis, same shape again — seeded
    // synchronously, collected here, passed *explicitly*. Like colorTheme, its
    // LinexaTheme parameter has a default, so omitting it would silently ignore
    // the persisted style. Independent of themeMode and colorTheme.
    val designStyle by appSettings.designStyle.collectAsState()

    // Prompt Native command bar (D1/G-3): `files`, `pkg` and `term` need a
    // workspace. The resolver reads the workspace rows (mapper only — it does
    // not run HomeViewModel's enrichment or filesystem pass) and prefers the
    // active runtime, then the newest launchable workspace.
    val commandPaletteViewModel: CommandPaletteViewModel = hiltViewModel()
    val commandWorkspaceId by commandPaletteViewModel.targetWorkspaceId.collectAsState()

    // Localization: the whole tree — stringResource, dialogs, locale-aware
    // formatting — is re-provided from this one place. Recreating the activity
    // for a language change (the platform's default) would tear down the nav
    // graph and the workspace's terminal surface, so instead the localized
    // context is swapped in place.
    //
    // Layout-direction decision (2026-12-06): Persian uses a genuine RTL
    // application layout. The direction is derived once, here, from the
    // resolved language through AppLocale.layoutDirectionFor, so no screen or
    // nested component can invent its own direction. Embedded-Linux content
    // (terminal, shell, code, paths, VNC) opts out locally through
    // EmbeddedLinuxSurface; that is a scoped LTR island, not a global policy.
    // See docs/design/ACCESSIBILITY_AND_LOCALIZATION.md
    val baseContext = LocalContext.current
    val appLanguage by appSettings.appLanguage.collectAsState()
    val effectiveLanguage = remember(baseContext, appLanguage) {
        AppLocale.effectiveLanguage(baseContext, appLanguage)
    }
    val localizedContext = remember(baseContext, effectiveLanguage) {
        AppLocale.localizedContext(baseContext, effectiveLanguage)
    }
    val layoutDirection = remember(effectiveLanguage) {
        when (AppLocale.layoutDirectionFor(effectiveLanguage)) {
            AppLayoutDirection.RTL -> LayoutDirection.Rtl
            AppLayoutDirection.LTR -> LayoutDirection.Ltr
        }
    }

    // Prompt Native command bar (D1): the only services it may reach are the
    // existing theme-mode setter, the existing workspace destinations and
    // per-screen filter hooks. `files`/`pkg`/`term` resolve a workspace id
    // above and navigate its real Files / Packages / Terminal surface; the bar
    // never executes a command, starts a process or reaches the terminal engine.
    val commandHost = remember(appSettings, commandWorkspaceId, navController) {
        CommandHost(
            onDarkTheme = { dark ->
                appSettings.setThemeMode(
                    if (dark) com.fem.linexa.domain.settings.ThemeMode.DARK
                    else com.fem.linexa.domain.settings.ThemeMode.LIGHT
                )
            },
            workspaceId = commandWorkspaceId,
            onOpenWorkspaceArea = { workspaceId, area ->
                navController.navigate(Routes.workspace(workspaceId, openTarget = area.verb)) {
                    launchSingleTop = true
                }
            }
        )
    }

    CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalConfiguration provides localizedContext.resources.configuration,
        LocalLayoutDirection provides layoutDirection,
        LocalCommandHost provides commandHost
    ) {
        LinexaTheme(
            darkTheme = darkTheme,
            colorTheme = colorTheme,
            designStyle = designStyle
        ) {
            // paint the root Surface with the same color every Scaffold
            // uses (MaterialTheme.colorScheme.background), so the window
            // background, the NavHost crossfades, and the empty areas between
            // screens all match — the confirm -> install transition no longer
            // flashes the default `surface` color underneath.
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AppNavGraph(
                        navController = navController,
                        introPath = pendingIntroPath,
                        onIntroPathHandled = { pendingIntroPath = null }
                    )
                    if (introVisible) {
                        IntroScreen(
                            appLanguage = appLanguage,
                            onLanguageChange = appSettings::setAppLanguage,
                            onComplete = { path ->
                                pendingIntroPath = path
                                introViewModel.completeIntro()
                            }
                        )
                    }
                }
            }
        }
    }
}
