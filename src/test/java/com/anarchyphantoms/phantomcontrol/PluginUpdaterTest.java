package com.anarchyphantoms.phantomcontrol;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    void rollbackFindsTheReleaseFromAnyLengthOrCaseOfHash() {
        assertEquals("git-c4fe77e", PluginUpdater.rollbackTag("c4fe77e"));
        assertEquals("git-c4fe77e", PluginUpdater.rollbackTag("c4fe77e5f8"));
        assertEquals("git-c4fe77e", PluginUpdater.rollbackTag("C4FE77E5F89435263D0C9A742F81B2A9702AAE35"));
    }

    @Test
    void aLongerHashMustMatchTheCommitTheReleaseWasBuiltFrom() {
        PluginUpdater.ReleaseInfo release = PluginUpdater.ReleaseInfo.parse(
                "{\"tag_name\": \"git-c4fe77e\", \"target_commitish\": \"c4fe77e5f89435263d0c9a742f81b2a9702aae35\"}");

        assertTrue(release.canBeCommit("c4fe77e"));
        assertTrue(release.canBeCommit("C4FE77E5F89435263D0C9A742F81B2A9702AAE35"));
        assertFalse(release.canBeCommit("c4fe77e000"), "same first 7 characters, different commit");
    }

    @Test
    void olderReleasesThatOnlyNameABranchAreStillAccepted() {
        PluginUpdater.ReleaseInfo release = PluginUpdater.ReleaseInfo.parse(
                "{\"tag_name\": \"git-e0b0dd3\", \"target_commitish\": \"main\"}");

        assertTrue(release.canBeCommit("e0b0dd3"));
        assertTrue(release.canBeCommit("e0b0dd3aaaa"));
    }

    @Test
    void aResponseThatIsNotAReleaseIsAnErrorNotAnEmptyRelease() {
        assertThrows(RuntimeException.class, () -> PluginUpdater.ReleaseInfo.parse("<html>proxy login</html>"));
    }
}
