package eu.kanade.tachiyomi.data.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AppUpdateCheckerTest {

    @Test
    fun `stable requires a newer official APK with release metadata`() {
        val stable = release("v1.0.5", versionCode = 10025)
        val update = parseAppUpdate(stable, AppUpdateChannel.Stable, 49)
        assertEquals(10025, update?.versionCode)
        assertEquals("Grimorio-IA-1.0.5-arm64.apk", update?.fileName)
        assertNull(parseAppUpdate(stable, AppUpdateChannel.Stable, 10025))
        assertNull(parseAppUpdate(stable, AppUpdateChannel.Stable, 10026))
        assertNull(parseAppUpdate(release("v1.0.5", 10025, digest = "invalid"), AppUpdateChannel.Stable, 49))
    }

    @Test
    fun `nightly ignores older previews drafts and stable builds`() {
        val releases = listOf(
            release("v1.0.6", 10032),
            release("nightly-28", 10028, prerelease = true),
            release("grimorio-ia-preview.6", 10029, prerelease = true),
            release("nightly-30", 10030, prerelease = true),
            release("nightly-31", 10031, prerelease = true, draft = true),
        ).joinToString(prefix = "[", postfix = "]")
        val update = parseAppUpdate(releases, AppUpdateChannel.Nightly, 10025)
        assertEquals("nightly-30", update?.tag)
        assertNull(parseAppUpdate(releases, AppUpdateChannel.Nightly, 10030))
    }

    private fun release(
        tag: String,
        versionCode: Int,
        prerelease: Boolean = false,
        draft: Boolean = false,
        digest: String = "sha256:${"a".repeat(64)}",
    ): String = """
        {
          "tag_name": "$tag", "prerelease": $prerelease, "draft": $draft,
          "assets": [{
            "name": "Grimorio-IA-${tag.removePrefix("v")}-arm64.apk",
            "label": "android-version-code:$versionCode", "digest": "$digest",
            "state": "uploaded", "size": 1000
          }]
        }
    """.trimIndent()
}
