package com.fem.linexa.domain.filemanager

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RootfsLinksTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var view: RootfsView

    @Before
    fun setUp() {
        val rootfs = File(tmp.root, "rootfs").apply { mkdirs() }
        File(rootfs, "home").mkdirs()
        File(rootfs, "mnt/shared").mkdirs()
        Files.createSymbolicLink(File(rootfs, "home/abs").toPath(), Paths.get("/mnt/shared"))
        Files.createSymbolicLink(File(rootfs, "home/rel").toPath(), Paths.get("../mnt/shared"))
        view = RootfsView(rootfs)
    }

    @Test
    fun `links into a mount are reported as the mount's guest path`() {
        assertEquals("/mnt/shared/a", view.followLinks("/home/abs/a", followFinal = false))
        assertEquals("/mnt/shared/d/a", view.followLinks("/home/rel/d/a", followFinal = false))
        assertEquals("/mnt/shared", view.followLinks("/home/abs", followFinal = true))
    }

    @Test
    fun `the entry itself is kept when the final link is not followed`() {
        assertEquals("/home/abs", view.followLinks("/home/abs", followFinal = false))
        assertEquals("/home/plain", view.followLinks("/home/plain", followFinal = true))
        assertEquals("/top", view.followLinks("/top", followFinal = false))
    }
}
