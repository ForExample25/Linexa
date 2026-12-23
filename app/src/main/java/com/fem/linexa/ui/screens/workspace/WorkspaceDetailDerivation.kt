package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceReadiness
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.service.rootfs.RootFsDescriptor

/**
 *  (NAV-) — the key that decides whether the expensive half of the
 * workspace-detail derivation has to run again.
 *
 * `WorkspaceDetailViewModel` observes the workspace row. Every Room write to
 * that row re-emits it, and the old pipeline answered each emission with a
 * rootfs disk-usage walk, a launch validation (another rootfs walk), a desktop
 * capability probe and, for a blocked workspace, a full bootstrap diagnosis.
 * The row can change in ways none of those depend on (a launch timestamp, a
 * custom-command edit, an attribute that only affects presentation), so the
 * work was paid for a state that could not have changed.
 *
 * The key contains exactly the inputs those expensive steps read:
 *
 *  - **`status`** — `WorkspaceLaunchValidator` branches on it before touching
 *    the disk, and a blocked/busy/installing row produces its readiness without
 *    a disk check at all. A `Broken` row also carries its reason *and* the
 *    identity the persisted diagnosis quotes (display name, distro), so those
 *    are part of the key only for the broken branch — two different reasons
 *    are two different diagnoses, and a rename must not reuse a report that
 *    says the old name;
 *  - **install progress** — while `Importing`, the rootfs is actively being
 *    written, so a progress change is a genuine disk change and must recompute
 *    (this is why it is part of the key rather than ignored);
 *  - **`attributes`** — feature configuration, the desktop intent/capability
 *    markers, the install source and the custom commands all live here, and
 *    several of them drive the capability probe and the retry affordance;
 *  - **`featureToggles`** — the desktop availability question is resolved from
 *    persisted toggles plus attributes plus the live probe.
 *
 * Deliberately absent from the ready/installed derivation: avatar,
 * `lastLaunchedAt`, `createdAt`, `runtimeConfig`, terminal/desktop settings.
 * They are read by the *cheap* render, which runs on every emission regardless.
 * The display name and distro appear only inside [blockedReportIdentity], where
 * they are genuinely quoted by the persisted diagnosis.
 *
 * Whole-map equality is intentional. Attributes are a small map on one row, and
 * narrowing it to "interesting keys" would mean this key and the derivation
 * could disagree — the failure mode would be a stale capability state, which is
 * exactly the defect class. A custom-command edit paying for one extra
 * probe is the cheaper error.
 */
internal data class WorkspaceDetailKey(
    val statusKind: String,
    /**
     * For a [WorkspaceStatus.Broken] row: every row field the persisted
     * diagnosis text quotes (reason, display name, distro) in one string, so a
     * change to any of them re-derives the report. Null for every other status,
     * which is what keeps a Ready workspace insensitive to a rename.
     */
    val blockedReportIdentity: String?,
    val statusProgressPermille: Int,
    val attributes: Map<String, String>,
    val featureToggles: Map<String, Boolean>
) {
    companion object {
        fun of(metadata: WorkspaceMetadata): WorkspaceDetailKey = WorkspaceDetailKey(
            statusKind = metadata.status.kind,
            blockedReportIdentity = metadata.blockedReportIdentity,
            statusProgressPermille = metadata.status.progressPermille,
            attributes = metadata.attributes,
            featureToggles = metadata.featureToggles
        )

        /** Stable identity for the status branch, without its payload. */
        private val WorkspaceStatus.kind: String
            get() = when (this) {
                WorkspaceStatus.Created -> "created"
                WorkspaceStatus.Installed -> "installed"
                WorkspaceStatus.Ready -> "ready"
                is WorkspaceStatus.Importing -> "importing"
                is WorkspaceStatus.Broken -> "broken"
                WorkspaceStatus.Repairing -> "repairing"
                WorkspaceStatus.Deleting -> "deleting"
            }

        /**
         * The diagnosis text is built from these row fields. Only a broken row
         * has one, so only a broken row pays for their changes.
         */
        private val WorkspaceMetadata.blockedReportIdentity: String?
            get() {
                val broken = status as? WorkspaceStatus.Broken ?: return null
                return buildString {
                    append(broken.reason).append('\u0000')
                    append(displayName).append('\u0000')
                    append(distro.name).append('\u0000')
                    append(distro.version)
                }
            }

        /**
         * Progress in permille, so float noise below a tenth of a percent does
         * not invalidate. That is far finer than the progress bar the value
         * drives, and much coarser than the raw float.
         */
        private val WorkspaceStatus.progressPermille: Int
            get() = (this as? WorkspaceStatus.Importing)
                ?.let { (it.progress * 1000f).toInt() }
                ?: 0
    }
}

/**
 * Everything in the detail state that needs the rootfs or the filesystem.
 *
 * Produced off the main thread, cached by [WorkspaceDetailKey], and consumed by
 * the cheap render. A sealed split rather than nullable fields makes the
 * invariant unrepresentable-if-wrong: a ready workspace always carries the
 * descriptor and the capability answer, and a non-ready one always carries its
 * diagnosis. Keeping it a plain immutable value is what makes the cache honest
 * — two emissions with the same key produce the same object, and a changed key
 * cannot silently reuse a stale capability answer.
 */
internal sealed interface WorkspaceDetailFacts {
    val storageUsedLabel: String
    val storageUsedFraction: Float
    val readiness: WorkspaceReadiness

    data class Ready(
        override val storageUsedLabel: String,
        override val storageUsedFraction: Float,
        override val readiness: WorkspaceReadiness.Ready,
        /** The installed image's own declaration, read once for the Commands tree. */
        val descriptor: RootFsDescriptor,
        /** Resolved with a live probe; the VNC-mode availability question. */
        val desktopEnabled: Boolean
    ) : WorkspaceDetailFacts

    data class NotReady(
        override val storageUsedLabel: String,
        override val storageUsedFraction: Float,
        override val readiness: WorkspaceReadiness,
        /** The full, once-built explanation shown by the blocked screen. */
        val diagnostics: String,
        val logPath: String?
    ) : WorkspaceDetailFacts
}

/**
 * The memo behind the split.
 *
 * Not thread-safe by design: it is only touched from the single `mapLatest`
 * collector in `WorkspaceDetailViewModel`, which is the only producer of this
 * state. Making it a separate, injectable-free class keeps the decision
 * ("reuse or recompute") JVM-testable without a Room database, a filesystem or
 * a Compose host.
 */
internal class WorkspaceDetailFactsCache {

    private var cachedKey: WorkspaceDetailKey? = null
    private var cachedValue: WorkspaceDetailFacts? = null

    /** Number of derivations that actually ran — the IO this cache avoids. */
    var computations: Int = 0
        private set

    /** Number of emissions that reused a derivation. */
    var reuseCount: Int = 0
        private set

    fun get(
        key: WorkspaceDetailKey,
        compute: () -> WorkspaceDetailFacts
    ): WorkspaceDetailFacts {
        val value = cachedValue
        if (value != null && cachedKey == key) {
            reuseCount++
            return value
        }
        val fresh = compute()
        computations++
        cachedKey = key
        cachedValue = fresh
        return fresh
    }
}
