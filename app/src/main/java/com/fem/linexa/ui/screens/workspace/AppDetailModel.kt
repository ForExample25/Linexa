package com.fem.linexa.ui.screens.workspace

/**
 * / — the pure state model of the app-detail destination.
 *
 * The destination receives only an `appId` from the nav route. Everything it
 * renders must be resolved from the SHARED [AppLauncherViewModel] state that
 * the Apps grid also uses, so the two surfaces can never disagree about which
 * apps exist.
 *
 * Three page states, and no fourth "guess":
 *
 *  - [Loading] — the catalog has not been resolved for this workspace yet.
 *    The UI shows a spinner and waits; it must not flash "not found" for an
 *    app that simply has not loaded.
 *  - [Found] — the id names an app in the resolved corpus.
 *  - [NotFound] — the catalog IS resolved and the id is not in it (a stale
 *    deep link, a removed catalog entry, or a typo). The UI shows a controlled
 *    error with a back action; it never crashes the workspace graph.
 *
 * Pure data → data: no Android, no I/O, JVM-tested.
 */
sealed interface AppDetailModel {

    /**
     * Identity of the *page* for transition purposes. A measured install-state
     * update changes the [Found] row but not this key, so the page never
     * re-runs its entrance animation just because a probe landed.
     */
    val contentKey: String

    /** The catalog has not resolved yet — show progress, not an error. */
    data object Loading : AppDetailModel {
        override val contentKey: String = "loading"
    }

    /** The id resolves to one catalog app. */
    data class Found(val row: AppLauncherViewModel.AppRow) : AppDetailModel {
        override val contentKey: String = "app:${row.app.id}"
    }

    /** The catalog resolved and does not contain [appId]. */
    data class NotFound(val appId: String) : AppDetailModel {
        override val contentKey: String = "not-found"
    }

    companion object {
        /**
         * Resolves the destination state. The first matching id wins; catalog
         * ids are unique by the parser's contract, so a duplicate is a
         * catalog defect rather than a detail-page decision.
         */
        fun resolve(appId: String, state: AppLauncherViewModel.LauncherState): AppDetailModel {
            if (!state.catalogReady) return Loading
            val row = state.apps.firstOrNull { it.app.id == appId }
                ?: return NotFound(appId)
            return Found(row)
        }
    }
}

/** The three containers the detail surface can show. */
enum class AppDetailPage {
    LOADING,
    CONTENT,
    NOT_FOUND
}

/** Maps a resolved model to its page container. */
fun AppDetailModel.page(): AppDetailPage = when (this) {
    AppDetailModel.Loading -> AppDetailPage.LOADING
    is AppDetailModel.Found -> AppDetailPage.CONTENT
    is AppDetailModel.NotFound -> AppDetailPage.NOT_FOUND
}

/**
 * the app-lifecycle bucket the detail surface renders.
 *
 * This is a pure, string-free translation of [AppState]; the screen owns the
 * localized text. Keeping it here lets JVM tests cover the state matrix
 * without a Compose/Robolectric host.
 */
enum class AppDetailStatus {
    /** No measurement has landed yet: say "Checking…", never a fake verdict. */
    CHECKING,
    NOT_INSTALLED,
    INSTALLING,
    VERIFYING,
    INSTALLED,
    RUNNING,
    UPDATING,
    UNINSTALLING,
    FAILED,
    CANCELLED,
    INTERRUPTED;

    /** The user needs an explicit re-measure to leave this state. */
    val needsRefresh: Boolean
        get() = this == CHECKING || this == INTERRUPTED || this == FAILED || this == CANCELLED

    /** The state is a real lifecycle result, not an in-flight measurement. */
    val isFailure: Boolean
        get() = this == FAILED || this == CANCELLED

    companion object {
        /** Maps the combined lifecycle state to its presentation bucket. */
        fun of(state: AppState): AppDetailStatus = when (state) {
            AppState.Unknown -> CHECKING
            AppState.NotInstalled -> NOT_INSTALLED
            is AppState.Installing -> INSTALLING
            AppState.Verifying -> VERIFYING
            AppState.Installed -> INSTALLED
            is AppState.Running -> RUNNING
            is AppState.Updating -> UPDATING
            AppState.Uninstalling -> UNINSTALLING
            is AppState.Failed -> FAILED
            is AppState.Cancelled -> CANCELLED
            AppState.Interrupted -> INTERRUPTED
        }

        /**
         * The manager's own failure reason, when it supplied one. The detail
         * page echoes it verbatim rather than inventing a generic cause;
         * `null` means the job said nothing and the screen only states the
         * phase.
         */
        fun messageOf(state: AppState): String? = when (state) {
            is AppState.Failed -> state.message?.takeIf { it.isNotBlank() }
            is AppState.Cancelled -> state.message?.takeIf { it.isNotBlank() }
            else -> null
        }
    }
}
