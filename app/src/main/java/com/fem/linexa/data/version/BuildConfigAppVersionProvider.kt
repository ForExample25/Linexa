package com.fem.linexa.data.version

import com.fem.linexa.BuildConfig
import com.fem.linexa.domain.version.AppVersionProvider
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The real [AppVersionProvider], reading the variant's generated `BuildConfig`.
 *
 * `@Singleton` because the build identity is fixed for the lifetime of the process.
 */
@Singleton
class BuildConfigAppVersionProvider @Inject constructor() : AppVersionProvider {

    override val versionCode: Int = BuildConfig.VERSION_CODE

    override val versionName: String? = BuildConfig.VERSION_NAME
}
