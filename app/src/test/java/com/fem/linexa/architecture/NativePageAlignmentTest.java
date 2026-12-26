package com.fem.linexa.architecture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

/**
 * Every arm64 library in the source tree must load on a 16 KiB-page kernel
 * (LIN-AUD-005). 32-bit ABIs have no 16 KiB requirement.
 *
 * <p>Previously {@code libtermux.so} was excepted because the upstream prebuilt
 * was 4 KiB-aligned; it is now rebuilt with 16 KiB alignment by
 * {@code terminal-emulator/scripts/rebuild-libtermux.sh}, so no exceptions
 * remain.
 */
public class NativePageAlignmentTest {

    private static final List<String> KNOWN_MISALIGNED = Collections.emptyList();

    @Test
    public void everyArm64LibraryIs16KiBAligned() throws IOException {
        List<String> misaligned = new ArrayList<>();
        int checked = 0;
        for (String directory : new String[] {
            "src/main/jniLibs/arm64-v8a",
            "../terminal-emulator/src/main/jniLibs/arm64-v8a",
        }) {
            File[] libraries = new File(directory).listFiles((dir, name) -> name.endsWith(".so"));
            assertTrue("no libraries found in " + new File(directory).getAbsolutePath(),
                libraries != null && libraries.length > 0);
            for (File library : libraries) {
                checked++;
                if (smallestLoadAlignment(library) < 0x4000) {
                    misaligned.add(library.getName());
                }
            }
        }
        Collections.sort(misaligned);
        assertTrue(checked > 1);
        assertEquals(KNOWN_MISALIGNED, misaligned);
    }

    /** The smallest {@code p_align} among the PT_LOAD headers of an ELF64 file. */
    private static long smallestLoadAlignment(File library) throws IOException {
        ByteBuffer elf = ByteBuffer.wrap(Files.readAllBytes(library.toPath()))
            .order(ByteOrder.LITTLE_ENDIAN);
        assertEquals("not ELF: " + library, 0x464c457f, elf.getInt(0));
        assertEquals("not ELF64: " + library, 2, elf.get(4));
        int tableOffset = (int) elf.getLong(0x20);
        int entrySize = elf.getShort(0x36);
        int entries = elf.getShort(0x38);
        long smallest = Long.MAX_VALUE;
        for (int i = 0; i < entries; i++) {
            int header = tableOffset + i * entrySize;
            if (elf.getInt(header) == 1) {
                smallest = Math.min(smallest, elf.getLong(header + 48));
            }
        }
        assertTrue("no PT_LOAD: " + library, smallest != Long.MAX_VALUE);
        return smallest;
    }
}
