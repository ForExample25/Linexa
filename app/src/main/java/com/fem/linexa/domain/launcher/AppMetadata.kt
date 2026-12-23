package com.fem.linexa.domain.launcher

import com.fem.linexa.service.commands.QuickAppKind
import com.fem.linexa.service.commands.QuickAppRequirement
import com.fem.linexa.service.commands.QuickLibc
import kotlin.math.round

/**
 * the app-details metadata panel's value-only model.
 *
 * The rule this type exists to enforce is the audit's: **only facts the
 * catalog declared or the guest measured may be rendered**. Every optional
 * field stays null/empty when the catalog did not state it; nothing is derived
 * from the app's name, description or commands. A v1 entry (`meta == null`)
 * therefore has no publisher, size, license or compatibility claim at all.
 *
 * [compatibility] is the evaluation against a measured [AppEnvironment]:
 * an empty issue list means "nothing was disproved", not "compatible".
 *
 * The installed version is deliberately absent from this type: it is a
 * measurement of the guest, produced by
 * [com.fem.linexa.service.installer.AppVersionVerifier] only after the app is
 * installed. Keeping it out prevents a catalog value from masquerading as a
 * measured version.
 */
data class AppMetadataFacts(
    val kind: QuickAppKind? = null,
    val publisher: String? = null,
    val license: String? = null,
    val sizeEstimateMb: Double? = null,
    val prerequisites: List<String> = emptyList(),
    val requires: List<QuickAppRequirement> = emptyList(),
    val architectures: List<String> = emptyList(),
    val libcs: List<QuickLibc> = emptyList(),
    val compatibility: AppCompatibility = AppCompatibility()
) {

    /** `12 MB` / `12.5 MB`, or null when the catalog declared no size. */
    val sizeLabel: String?
        get() = sizeEstimateMb?.let(::formatMegabytes)

    /** True when at least one declared fact can be shown; otherwise the card hides. */
    val hasDeclaredFacts: Boolean
        get() = kind != null ||
            publisher != null ||
            license != null ||
            sizeLabel != null ||
            prerequisites.isNotEmpty() ||
            requires.isNotEmpty() ||
            architectures.isNotEmpty() ||
            libcs.isNotEmpty()

    /** True when the catalog declared an arch/libc claim the evaluator can check. */
    val hasCompatibilityDeclaration: Boolean
        get() = architectures.isNotEmpty() || libcs.isNotEmpty()

    companion object {

        /**
         * Maps [app]'s declared metadata and the evaluated compatibility.
         *
         * [environment] is built from measured workspace facts by
         * [LauncherCompatibility.environmentFor]; its defaults are "unknown",
         * so a preview or a caller without toggles cannot invent a warning.
         */
        fun of(
            app: LauncherApp,
            environment: AppEnvironment = AppEnvironment()
        ): AppMetadataFacts {
            val meta = app.meta
            return AppMetadataFacts(
                kind = meta?.kind,
                publisher = meta?.publisher,
                license = meta?.license,
                // The schema records only a positive, measured size; a
                // manually built zero/negative value is not a fact to render.
                sizeEstimateMb = meta?.sizeEstimateMb?.takeIf { it > 0.0 },
                prerequisites = app.prerequisites,
                requires = meta?.requires.orEmpty(),
                architectures = meta?.arch.orEmpty(),
                libcs = meta?.libc.orEmpty(),
                compatibility = LauncherCompatibility.evaluate(meta, environment)
            )
        }
    }
}

/**
 * One-decimal MB label, shared with the launcher tile so both surfaces state
 * the catalog's size identically. This formats a declared number; it never
 * estimates or rounds a missing value into existence.
 */
fun formatMegabytes(value: Double): String {
    val rounded = round(value * 10.0) / 10.0
    val text = if (rounded % 1.0 == 0.0) rounded.toLong().toString() else rounded.toString()
    return "$text MB"
}
