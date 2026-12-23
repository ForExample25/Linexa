package com.fem.linexa.domain.filemanager

import com.fem.linexa.core.filesystem.RootfsPathGuard

/**
 * The guest path that [guestPath] really names once symlinks inside the rootfs
 * are followed.
 *
 * Bind-mount rules are written in guest paths, so they must be applied to this
 * result: `~/shared/a` with `~/shared -> /mnt/shared` belongs to the shared
 * folder, not to the empty rootfs directory underneath the mount.
 *
 * With [followFinal] false only the parent is resolved, for operations on a
 * directory entry itself. An unresolvable path is returned unchanged; the
 * containment guard rejects it again at the point of use.
 */
internal fun RootfsView.followLinks(guestPath: String, followFinal: Boolean): String {
    if (guestPath == "/") return guestPath
    val cut = guestPath.lastIndexOf('/')
    val head = if (followFinal) guestPath else guestPath.substring(0, cut).ifEmpty { "/" }
    val tail = if (followFinal) "" else guestPath.substring(cut)
    val root = RootfsPathGuard.canonicalRoot(rootfs) ?: return guestPath
    val resolution = RootfsPathGuard.resolveGuestPath(rootfs, head)
        as? RootfsPathGuard.Resolution.Inside ?: return guestPath
    val relative = root.relativize(resolution.resolvedPath).joinToString("/")
    return if (relative.isEmpty()) "/" + tail.trimStart('/') else "/$relative$tail"
}
