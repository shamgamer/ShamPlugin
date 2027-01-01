package dev.shoam;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class UpdateCheckerTest {
    @Test void bundledCompatibilityFillsMissingReleaseOnly() throws Exception {
        var remote = new JsonObject();
        var bundled = VersionSupportChecker.supportData(remote, "27.1.0");
        assertEquals("1.21~26.4.1", bundled.getAsJsonObject("27.1.0").getAsJsonArray("working").get(0).getAsString());
        remote.add("27.1.0", new JsonObject());
        assertSame(remote, VersionSupportChecker.supportData(remote, "27.1.0"));
    }

    @Test void primaryDownloadWinsWithFirstUsableFileAsFallback() {
        var release = JsonParser.parseString("""
                {"files":[{},{"url":"extra"},{"url":"plugin","primary":true}]}
                """).getAsJsonObject();
        assertEquals("plugin", UpdateChecker.downloadUrl(release));
        release.getAsJsonArray("files").remove(2);
        assertEquals("extra", UpdateChecker.downloadUrl(release));
    }

    @Test
    void higherVersionsWinOverLaterBackportsAndPrereleasesRespectTheToggle() {
        var versions = JsonParser.parseString("""
                [
                  {"version_number":"27.1.0","version_type":"release","date_published":"2026-12-01","id":"upgrade"},
                  {"version_number":"26.3.1","version_type":"release","date_published":"2026-12-03","id":"backport"},
                  {"version_number":"27.2.0-beta.1","version_type":"beta","date_published":"2026-12-02","id":"beta"},
                  {"version_number":"99999999999.0","version_type":"release","date_published":"2026-12-04"},
                  {"version_number":{},"version_type":"release","date_published":"2026-12-05"}
                ]
                """).getAsJsonArray();

        assertEquals("upgrade", UpdateChecker.selectLatestVersion(versions, false).get("id").getAsString());
        assertEquals("beta", UpdateChecker.selectLatestVersion(versions, true).get("id").getAsString());
    }

    @Test
    void equalVersionNumbersUseTheMostRecentPublication() {
        var versions = JsonParser.parseString("""
                [
                  {"version_number":"v27.1.0","version_type":"release","date_published":"2026-12-01","id":"first"},
                  {"version_number":"27.1.0","version_type":"release","date_published":"2026-12-02","id":"latest"}
                ]
                """).getAsJsonArray();

        assertEquals("latest", UpdateChecker.selectLatestVersion(versions, false).get("id").getAsString());
        assertNull(UpdateChecker.selectLatestVersion(JsonParser.parseString("[]").getAsJsonArray(), false));
    }
}
