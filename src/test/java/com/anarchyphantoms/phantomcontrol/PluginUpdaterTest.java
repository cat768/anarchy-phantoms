package com.anarchyphantoms.phantomcontrol;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers how /ap update and /ap rollback read GitHub's release response.
 * github-release-latest.json is a real, unedited (only re-indented) response
 * from the Releases API for this repository's "latest" release: hand-written
 * samples are how the nested "uploader" object got missed before.
 */
class PluginUpdaterTest {

    private static final String DOWNLOADS = "https://github.com/cat768/anarchy-phantoms/releases/download/latest/";

    private static String realResponse() throws IOException {
        try (InputStream in = PluginUpdaterTest.class.getResourceAsStream("/github-release-latest.json")) {
            assertNotNull(in, "missing test resource");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void findsTheJarAndItsDigestInARealGitHubResponse() throws IOException {
        PluginUpdater.ReleaseInfo release = PluginUpdater.ReleaseInfo.parse(realResponse());

        assertEquals("latest", release.tagName);
        assertEquals(DOWNLOADS + "anarchy-phantoms-latest.jar", release.assetUrl);
        assertEquals(DOWNLOADS + "anarchy-phantoms-latest.jar.sha256", release.digestAssetUrl);
        assertTrue(release.body.contains("SHA-256: `"), "release notes must come through unescaped");
    }

    @Test
    void releaseWithoutADigestHasNoDigestUrl() {
        // Releases from before checksums existed; stageAsync refuses these.
        PluginUpdater.ReleaseInfo release = PluginUpdater.ReleaseInfo.parse("""
                {"tag_name": "git-8d6361a", "body": null, "assets": [
                  {"name": "a.jar", "uploader": {"login": "x"}, "browser_download_url": "https://example.com/a.jar"}]}""");

        assertEquals("https://example.com/a.jar", release.assetUrl);
        assertNull(release.digestAssetUrl);
        assertNull(release.body);
    }

    @Test
    void releaseWithoutAssetsHasNoUrls() {
        PluginUpdater.ReleaseInfo release = PluginUpdater.ReleaseInfo.parse("{\"tag_name\": \"latest\", \"assets\": []}");

        assertNull(release.assetUrl);
        assertNull(release.digestAssetUrl);
    }

    @Test
    void aResponseThatIsNotAReleaseIsAnErrorNotAnEmptyRelease() {
        assertThrows(RuntimeException.class, () -> PluginUpdater.ReleaseInfo.parse("<html>proxy login</html>"));
    }
}
