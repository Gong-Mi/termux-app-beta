package com.termux.filepicker;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.content.pm.ProviderInfo;
import android.database.Cursor;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.nio.file.Files;

/**
 * SAF listing of a directory whose children cannot be read.
 *
 * File.listFiles() returns null when the directory cannot be opened (permission denied, or the
 * directory disappearing between the id lookup and the listing). The provider must report an
 * empty directory instead of throwing into the framework's cursor query.
 */
@RunWith(RobolectricTestRunner.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class TermuxDocumentsProviderUnreadableDirTest {

    @Test
    public void unreadableDirectoryListsNoChildren() throws Exception {
        File directory = Files.createTempDirectory("saf-unreadable").toFile();
        assertTrueOwnerCanSeeButNotOpen(directory);
        try {
            TermuxDocumentsProvider provider = new TermuxDocumentsProvider();
            ProviderInfo info = new ProviderInfo();
            info.authority = "com.termux.files";
            info.exported = true;
            info.grantUriPermissions = true;
            info.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS;
            info.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS;
            provider.attachInfo(RuntimeEnvironment.getApplication(), info);

            NullPointerException thrown = null;
            Cursor cursor = null;
            try {
                cursor = provider.queryChildDocuments(directory.getAbsolutePath(), null, (String) null);
            } catch (NullPointerException e) {
                thrown = e;
            }

            assertNull("an unreadable directory must list no children instead of throwing", thrown);
            assertEquals("no children can be read, so none are listed", 0, cursor.getCount());
            cursor.close();
        } finally {
            directory.setReadable(true, false);
            directory.delete();
        }
    }

    private static void assertTrueOwnerCanSeeButNotOpen(File directory) {
        directory.setReadable(false, false);
        // The fixture is only meaningful when the JVM really cannot open the directory.
        org.junit.Assert.assertTrue("fixture: listFiles() must return null for this directory",
            directory.listFiles() == null);
    }
}
