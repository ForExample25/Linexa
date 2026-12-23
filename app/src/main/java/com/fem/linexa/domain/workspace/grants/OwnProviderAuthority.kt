package com.fem.linexa.domain.workspace.grants

/**
 * Supplies the DocumentsProvider authority of the **running** app package.
 *
 * The manifest declares `android:authorities="${applicationId}.docs"`, so the
 * production app, the `.recoverytest` variant and the `.lab` variant each have
 * a different authority. A hardcoded production authority would silently miss
 * the other two and let a workspace pick Linexa's own provider.
 */
fun interface ProviderAuthoritySource {
    fun authority(): String
}

/**
 * Pure authority resolution: `<packageName>.docs`, with no fallback.
 *
 * A blank package is a programming error, not a reason to guess. Returning a
 * wrong authority would disable the own-provider rejection, so this throws.
 */
object OwnProviderAuthority {

    const val DOCUMENTS_PROVIDER_SUFFIX: String = ".docs"

    fun forPackage(packageName: String): String {
        require(packageName.isNotBlank()) {
            "package name must not be blank when resolving the own DocumentsProvider authority"
        }
        require(packageName.none { it.isWhitespace() || it == '/' || it == '\\' }) {
            "package name contains characters that cannot form a provider authority"
        }
        return packageName + DOCUMENTS_PROVIDER_SUFFIX
    }
}
