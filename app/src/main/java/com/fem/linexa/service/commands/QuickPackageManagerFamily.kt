package com.fem.linexa.service.commands

import java.util.Locale

/**
 * The package-manager family a catalog distribution resolves to — the key a
 * schema-v2 application's `variants` map uses.
 *
 * This is deliberately **family**, not distribution: `ubuntu` and `debian`
 * share `apt`, because their package commands are the same and duplicating a
 * variant per distro would recreate the catalog repetition removes. A
 * distribution that genuinely differs keeps its own application node (or
 * version rule); it does not get a private family.
 *
 * Unknown/portable branches return `null` — never a guessed family, for the
 * same reason the resolver never falls back to another distro's commands.
 */
object QuickPackageManagerFamily {

    const val APT: String = "apt"
    const val APK: String = "apk"
    const val DNF: String = "dnf"
    const val PACMAN: String = "pacman"

    /** Every family a `variants` map may declare (mirrors the parser's vocabulary). */
    val ALL: Set<String> = setOf(APT, APK, DNF, PACMAN)

    /** The family for [distroKey], or null when the key is unknown/portable. */
    fun of(distroKey: String?): String? =
        when (distroKey?.trim()?.lowercase(Locale.US)) {
            "ubuntu", "debian" -> APT
            "alpine" -> APK
            "fedora" -> DNF
            "arch" -> PACMAN
            else -> null
        }
}
