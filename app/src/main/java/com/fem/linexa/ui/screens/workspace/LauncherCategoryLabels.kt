package com.fem.linexa.ui.screens.workspace

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.fem.linexa.R

/**
 * the launcher category chips' localisation layer.
 *
 * The catalog names a category/group in English (`Browsers`, `Shell &
 * Utilities`); those names are content and may be reworded. The stable key is
 * the node id the parser already carries ([com.fem.linexa.domain.launcher.LauncherApp.categoryId]),
 * so every known id maps to a string resource here and nothing is translated
 * by matching the English text.
 *
 * A missing id (a third-party catalog, or an app at the root) falls back to the
 * catalog's own name — the generic fallback exists for the unknown, never for
 * a category this app ships. Both `values/` and `values-fa/` must define every
 * entry; `LauncherCategoryLabelsTest` parses both files and fails otherwise.
 */
object LauncherCategoryLabels {

    /** Catalog category/group id → chip label resource. */
    private val RESOURCES: Map<String, Int> = mapOf(
        "system" to R.string.launcher_category_system,
        "software-management" to R.string.launcher_category_software_management,
        "browsers" to R.string.launcher_category_browsers,
        "development" to R.string.launcher_category_development,
        "jetbrains" to R.string.launcher_category_jetbrains,
        "windows-software" to R.string.launcher_category_windows_software,
        "networking" to R.string.launcher_category_networking,
        "shell-utilities" to R.string.launcher_category_shell_utilities,
        "general-system" to R.string.launcher_category_general_system
    )

    /** The label resource for a catalog id, or null when the id is unknown. */
    @StringRes
    fun resourceFor(categoryId: String?): Int? = categoryId?.let { RESOURCES[it] }

    /** Every id this build translates — the coverage test walks it. */
    fun knownIds(): Set<String> = RESOURCES.keys
}

/**
 * A chip label: the translated resource for a known catalog id, or [fallback]
 * (the catalog's own name) for an unknown one.
 */
@Composable
fun launcherCategoryLabel(categoryId: String?, fallback: String): String {
    val res = LauncherCategoryLabels.resourceFor(categoryId) ?: return fallback
    return stringResource(res)
}
