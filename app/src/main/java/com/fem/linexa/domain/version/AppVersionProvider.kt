package com.fem.linexa.domain.version

/**
 * The running build's identity.
 *
 * An interface rather than direct `BuildConfig` reads at the call site because
 * `BuildConfig` is generated per variant and is not meaningfully on the unit-test
 * classpath (the same reason `AppVersionLabel` takes its values as parameters
 * instead of reading them). Behind this seam, version-dependent rules are testable
 * against plain values without reinstalling APKs by hand.
 *
 * The call sites that only *render* the version — such as the Global Settings footer
 * — deliberately read `BuildConfig` directly: they decide nothing with it, so they
 * have nothing to gain from injection, and changing them would be an unrelated edit.
 */
interface AppVersionProvider {

    /**
     * `versionCode` of the running build — the authoritative update identifier.
     *
     * `versionCode`, not `versionName`, for the same reason Android uses it to decide
     * whether one APK may replace another: it is monotonic and unique per build, while
     * `versionName` is a display string that several builds can share (every Linexa
     * build so far is named `1.0`).
     */
    val versionCode: Int

    /** `versionName` of the running build, or null if the build declared none. */
    val versionName: String?
}
