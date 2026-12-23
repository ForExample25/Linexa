package com.fem.linexa.domain.distro

/**
 * One distribution family in the install picker.
 *
 * The catalog can publish several selectable releases for the same family
 * (`debian-12` and `debian-13`), while a bundled family has exactly one entry.
 * Grouping is deliberately presentation-only: [entries] keeps every manifest
 * in the order the repository supplied it, so nothing can be filtered out by
 * opening the picker.
 */
data class DistroFamilyGroup(
    /** Canonical family id (`debian`), shared by every release in the group. */
    val familyId: String,
    /** Family label with any per-release suffix removed (`Debian`). */
    val displayName: String,
    val entries: List<DistroManifest>
) {
    val isMultiRelease: Boolean get() = entries.size > 1
}

/**
 * Groups [distros] by [DistroManifest.id] without dropping or reordering
 * entries.
 *
 * The first occurrence of a family decides its position in the result and its
 * display label. Family labels are derived from the common display-name prefix
 * of the releases, so `Debian 12` + `Debian 13` renders as `Debian` while a
 * single `Ubuntu` entry keeps its full name.
 */
fun groupDistrosByFamily(distros: List<DistroManifest>): List<DistroFamilyGroup> {
    val families = LinkedHashMap<String, MutableList<DistroManifest>>()
    distros.forEach { manifest ->
        families.getOrPut(manifest.id) { mutableListOf() } += manifest
    }
    return families.map { (familyId, entries) ->
        DistroFamilyGroup(
            familyId = familyId,
            displayName = commonDisplayName(entries),
            entries = entries.toList()
        )
    }
}

/**
 * The longest leading run of whole words shared by every release's display
 * name. Falls back to the first entry's name when the releases share no word
 * (`Debian` vs `Debian GNU/Linux` still shares `Debian`).
 */
internal fun commonDisplayName(entries: List<DistroManifest>): String {
    val first = entries.firstOrNull()?.displayName?.trim().orEmpty()
    if (entries.size <= 1) return first
    val shared = first.split(Regex("\\s+")).toMutableList()
    entries.drop(1).forEach { entry ->
        val words = entry.displayName.trim().split(Regex("\\s+"))
        var keep = 0
        while (keep < shared.size && keep < words.size &&
            shared[keep].equals(words[keep], ignoreCase = true)
        ) {
            keep++
        }
        shared.subList(keep, shared.size).clear()
    }
    val prefix = shared.joinToString(" ").trim()
    return prefix.ifBlank { first }
}
