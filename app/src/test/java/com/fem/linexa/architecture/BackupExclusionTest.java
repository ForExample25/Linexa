package com.fem.linexa.architecture;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;

/**
 * LIN-AUD-014: files under {@code filesDir} that are caches, downloads or tied
 * to a workspace stay out of Auto Backup and device transfer.
 */
public class BackupExclusionTest {

    private static final String[] EXCLUDED = {
        "workspaces", "rootfs-downloads", "updates", "workspace-sizes.properties", "logs", "bootstrap",
    };

    @Test
    public void everyRuleSetExcludesTheSameFiles() throws IOException {
        assertExcluded("src/main/res/xml/backup_rules.xml", 1);
        // cloud-backup and device-transfer
        assertExcluded("src/main/res/xml/data_extraction_rules.xml", 2);
    }

    private static void assertExcluded(String file, int sections) throws IOException {
        String xml = new String(Files.readAllBytes(new File(file).toPath()), StandardCharsets.UTF_8);
        for (String path : EXCLUDED) {
            String rule = "<exclude domain=\"file\" path=\"" + path + "\" />";
            int count = xml.split(java.util.regex.Pattern.quote(rule), -1).length - 1;
            assertEquals(file + " " + path, sections, count);
        }
    }
}
