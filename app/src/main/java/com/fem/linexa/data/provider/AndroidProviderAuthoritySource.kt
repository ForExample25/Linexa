package com.fem.linexa.data.provider

import android.content.Context
import com.fem.linexa.domain.workspace.grants.OwnProviderAuthority
import com.fem.linexa.domain.workspace.grants.ProviderAuthoritySource
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android adapter for the own-provider authority.
 *
 * `Context.packageName` is the authoritative runtime package: the application
 * id suffix of the active build (`com.fem.linexa`, `….recoverytest`, `….lab`)
 * is already included, so appending `.docs` matches the manifest's
 * `${applicationId}.docs` exactly. There is no compiled-in fallback.
 */
@Singleton
class AndroidProviderAuthoritySource @Inject constructor(
    @ApplicationContext context: Context
) : ProviderAuthoritySource {

    private val resolved: String = OwnProviderAuthority.forPackage(context.packageName)

    override fun authority(): String = resolved
}
