package com.fem.linexa.domain.workspace.access

/** Android-side authorization relevant to one capability. */
enum class AuthorizationState {
    /** The platform/build requires no permission or picker for this capability. */
    NOT_REQUIRED,

    /** The user or system has granted what is needed. */
    GRANTED,

    /** A permission is required but has not been requested/granted yet. */
    NOT_GRANTED,

    /** The user explicitly denied the permission. */
    DENIED,

    /** The host cannot determine the state (fail closed: wait, do not enable). */
    UNKNOWN
}

/**
 * Domain port for the Android facts the resolver is not allowed to query
 * directly. Keeping this interface free of `android.*` imports lets the whole
 * policy stay pure and JVM-testable (ADR-41).
 *
 *  ships no Android implementation. supplies the real adapter;
 * until then callers use [NoAndroidGates] (or a test double).
 */
interface AndroidCapabilityState {
    fun sdkInt(): Int

    /** Whether the device/build can provide the capability at all. */
    fun hasFeature(capability: WorkspaceCapability): Boolean

    /** Current authorization; see [AuthorizationState]. */
    fun authorization(capability: WorkspaceCapability): AuthorizationState
}

/**
 * An explicit "no Android gate" fixture for pure policy tests and for callers
 * that have not wired a platform adapter yet. It does not claim that a real
 * device grants anything; production wiring must pass a real implementation.
 */
object NoAndroidGates : AndroidCapabilityState {
    override fun sdkInt(): Int = Int.MAX_VALUE

    override fun hasFeature(capability: WorkspaceCapability): Boolean = true

    override fun authorization(capability: WorkspaceCapability): AuthorizationState =
        AuthorizationState.NOT_REQUIRED
}
