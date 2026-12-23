package com.fem.linexa.data.provider

import android.content.Context
import android.content.pm.PackageManager
import com.fem.linexa.domain.workspace.grants.ProviderAvailability
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A provider is available when its package/component resolves. A disabled,
 * uninstalled or removable-volume provider fails closed; the grant is never
 * treated as usable just because a persisted URI still exists.
 */
@Singleton
class AndroidProviderAvailability @Inject constructor(
    @ApplicationContext private val context: Context
) : ProviderAvailability {

    override suspend fun isAvailable(authority: String): Boolean =
        withContext(Dispatchers.IO) {
            if (authority.isBlank()) return@withContext false
            try {
                @Suppress("DEPRECATION")
                context.packageManager.resolveContentProvider(authority, 0) != null
            } catch (_: PackageManager.NameNotFoundException) {
                false
            } catch (_: Exception) {
                false
            }
        }
}
