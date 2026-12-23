package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.ui.screens.workspace.AppInstallTracker.InstalledState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * the app-detail destination's pure resolution model.
 *
 * The load-bearing distinction is Loading vs NotFound: an unresolved catalog
 * must not flash "app not found" for an id that will resolve a moment later,
 * and a resolved catalog with an absent id must not spin forever.
 */
class AppDetailModelTest {

    private fun app(id: String) = LauncherApp(
        id = id,
        name = id.substringAfter(':'),
        description = null,
        iconKey = null,
        category = null,
        launchCommand = null,
        installCommand = null,
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

    private fun row(id: String) =
        AppLauncherViewModel.AppRow(app(id), InstalledState.INSTALLED)

    @Test
    fun anUnresolvedCatalogIsLoadingNotNotFound() {
        assertEquals(
            AppDetailModel.Loading,
            AppDetailModel.resolve(
                "builtin:gimp",
                AppLauncherViewModel.LauncherState(catalogReady = false)
            )
        )
    }

    @Test
    fun aResolvedCatalogWithTheIdFindsTheExactRow() {
        val gimp = row("builtin:gimp")
        val state = AppLauncherViewModel.LauncherState(
            apps = listOf(gimp, row("builtin:firefox")),
            catalogReady = true
        )

        assertSame(gimp, (AppDetailModel.resolve("builtin:gimp", state) as AppDetailModel.Found).row)
    }

    @Test
    fun aResolvedCatalogWithoutTheIdIsNotFound() {
        val state = AppLauncherViewModel.LauncherState(
            apps = listOf(row("builtin:gimp")),
            catalogReady = true
        )

        assertEquals(
            AppDetailModel.NotFound("builtin:removed-app"),
            AppDetailModel.resolve("builtin:removed-app", state)
        )
    }

    @Test
    fun aResolvedEmptyCatalogIsNotFoundNotLoading() {
        assertEquals(
            AppDetailModel.NotFound("builtin:anything"),
            AppDetailModel.resolve(
                "builtin:anything",
                AppLauncherViewModel.LauncherState(catalogReady = true)
            )
        )
    }

    @Test
    fun idsAreMatchedExactlyNeverBySuffixOrName() {
        val state = AppLauncherViewModel.LauncherState(
            apps = listOf(row("builtin:gimp")),
            catalogReady = true
        )

        assertEquals(
            AppDetailModel.NotFound("gimp"),
            AppDetailModel.resolve("gimp", state)
        )
        assertEquals(
            AppDetailModel.NotFound("GIMP"),
            AppDetailModel.resolve("GIMP", state)
        )
    }
}
