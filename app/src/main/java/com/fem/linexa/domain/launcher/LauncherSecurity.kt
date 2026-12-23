package com.fem.linexa.domain.launcher

import com.fem.linexa.service.commands.QuickAppRequirement

/**
 * the pure security facts behind the launcher's AI-agent warning.
 *
 * ## Why this is catalog-driven, not a name list
 *
 * An "AI agent" is not inferred from a title or a launch command. It is an
 * application whose schema-v2 metadata carries the [AI_AGENT_TAG] category tag
 * (the same vocabulary the catalog parser already validates). will add
 * more agents to the catalog; tagging them is the only change needed for this
 * warning to appear, and an untagged app is never mislabelled.
 *
 * ## What the warning may claim
 *
 * Everything here is a *fact read from the workspace*: shared storage,
 * clipboard and notifications come from the same resolved feature toggles the
 * Features tab renders. A `null` value means "not measured" and must be shown
 * as unknown, never as off. This object does not talk to Android or the guest,
 * so the whole matrix is JVM-testable.
 *
 * The isolated working directory is a **suggestion**, not an enforced sandbox:
 * the guest is PRoot, so `~/projects/<app>` is a separate cwd, not a security
 * boundary. The UI says so.
 */
object LauncherSecurity {

    /** Catalog category tag that marks an application as an AI agent. */
    const val AI_AGENT_TAG: String = "ai-agent"

    /** A guest surface the agent can reach while the workspace runs. */
    enum class Bridge {
        SHARED_STORAGE,
        CLIPBOARD,
        NOTIFICATIONS
    }

    /** One bridge's measured state; `null` means the app has no measurement. */
    data class BridgeStatus(val bridge: Bridge, val enabled: Boolean?)

    /** True only when the catalog explicitly tagged the app as an AI agent. */
    fun isAiAgent(app: LauncherApp): Boolean =
        app.meta?.categoryTags?.any {
            it.trim().equals(AI_AGENT_TAG, ignoreCase = true)
        } == true

    /** True when the catalog declared `requires: [storage]` for this app. */
    fun requiresSharedStorage(app: LauncherApp): Boolean =
        app.meta?.requires?.any { it == QuickAppRequirement.STORAGE } == true

    /**
     * The suggested isolated cwd, `~/projects/<slug>`.
     *
     *  consolidated the slug and path rules in [AppLaunchProfile], which
     * also composes the launch command. This delegate keeps the warning
     * card and its tests reading the same value the launcher actually uses.
     */
    fun isolatedWorkingDirectory(app: LauncherApp): String =
        AppLaunchProfile.isolatedWorkingDirectory(app)

    /**
     * The three bridges in display order, each with its measured state.
     *
     * Callers must render `null` as unknown. In particular, a preview or a
     * unit test that constructs an empty [AppEnvironment] must not produce a
     * warning that shared storage is on.
     */
    fun bridgeStatuses(environment: AppEnvironment): List<BridgeStatus> = listOf(
        BridgeStatus(Bridge.SHARED_STORAGE, environment.sharedStorageEnabled),
        BridgeStatus(Bridge.CLIPBOARD, environment.clipboardEnabled),
        BridgeStatus(Bridge.NOTIFICATIONS, environment.notificationsEnabled)
    )
}
