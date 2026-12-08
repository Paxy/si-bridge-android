package org.sibridge.reader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Update check: release JSON parsing and version comparison, no Android and no network. */
public class UpdateCheckerTest {

    private static final String RELEASE_JSON = "{\n"
            + "  \"url\": \"https://api.github.com/repos/Paxy/si-bridge-android/releases/473990753\",\n"
            + "  \"html_url\": \"https://github.com/Paxy/si-bridge-android/releases/tag/v1.0.4\",\n"
            + "  \"tag_name\": \"v1.0.4\",\n"
            + "  \"name\": \"SI Bridge 1.0.4\",\n"
            + "  \"assets\": [\n"
            + "    {\n"
            + "      \"name\": \"checksums.txt\",\n"
            + "      \"size\": 123,\n"
            + "      \"browser_download_url\": \"https://github.com/Paxy/si-bridge-android/releases/download/v1.0.4/checksums.txt\"\n"
            + "    },\n"
            + "    {\n"
            + "      \"name\": \"si-bridge-1.0.4.apk\",\n"
            + "      \"size\": 120000,\n"
            + "      \"browser_download_url\": \"https://github.com/Paxy/si-bridge-android/releases/download/v1.0.4/si-bridge-1.0.4.apk\"\n"
            + "    }\n"
            + "  ]\n"
            + "}";

    @Test
    public void parsesTagPageAndApkAsset() {
        UpdateChecker.Release r = UpdateChecker.parse(RELEASE_JSON);
        assertNotNull(r);
        assertEquals("v1.0.4", r.tag);
        assertEquals("1.0.4", r.version);
        assertEquals("https://github.com/Paxy/si-bridge-android/releases/tag/v1.0.4", r.htmlUrl);
        assertTrue(r.apkUrl.endsWith("si-bridge-1.0.4.apk"));
    }

    @Test
    public void ignoresNonApkAssets() {
        UpdateChecker.Release r = UpdateChecker.parse(RELEASE_JSON);
        assertFalse(r.apkUrl.endsWith("checksums.txt"));
    }

    @Test
    public void returnsNullWithoutTag() {
        assertNull(UpdateChecker.parse("{\"html_url\": \"x\"}"));
        assertNull(UpdateChecker.parse(null));
    }

    @Test
    public void comparesVersionsNumerically() {
        assertTrue(UpdateChecker.isNewer("v1.0.4", "1.0.3"));
        assertTrue(UpdateChecker.isNewer("1.10.0", "1.9.9"));
        assertTrue(UpdateChecker.isNewer("v2.0", "1.99.99"));
        assertTrue(UpdateChecker.isNewer("v1.0.4.1", "1.0.4"));
        assertFalse(UpdateChecker.isNewer("v1.0.3", "1.0.3"));
        assertFalse(UpdateChecker.isNewer("v0.9.9", "1.0.3"));
        assertFalse(UpdateChecker.isNewer(null, "1.0.3"));
    }

    @Test
    public void readsEscapedStrings() {
        assertEquals("a\"b\\c", UpdateChecker.readString("{\"x\": \"a\\\"b\\\\c\"}", 6));
    }
}
