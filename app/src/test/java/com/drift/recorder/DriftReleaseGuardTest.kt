package com.drift.recorder

import com.drift.recorder.ai.ModelDownloader
import com.drift.recorder.update.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Automated build-channel & release-channel guard tests that run on every PR and push to main.
 * Protects against the classic release regressions previously masked by manual MVP debug builds:
 * - Drift between ModelDownloader asset hashes and the APK model bundler script
 * - Malformed or insecure web-dist/version.json update manifests
 * - Accidental removal of critical R8/ProGuard keep rules or applicationId changes
 */
class DriftReleaseGuardTest {

    private fun repoRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return when {
            File(cwd, "web-dist/version.json").exists() -> cwd
            File(cwd.parentFile, "web-dist/version.json").exists() -> cwd.parentFile!!
            else -> error("Could not locate repository root from ${cwd.absolutePath}")
        }
    }

    @Test
    fun versionJsonManifestIsValidAndAcceptedByAppUpdater() {
        val manifestFile = File(repoRoot(), "web-dist/version.json")
        assertTrue("Missing web-dist/version.json", manifestFile.exists())

        val jsonText = manifestFile.readText()
        val parsed = AppUpdater.parseReleaseManifest(jsonText, currentVersionCode = 0)
        assertNotNull("web-dist/version.json must parse as a valid ReleaseInfo", parsed)
        assertTrue("versionCode must be >= 508", parsed!!.versionCode >= 508)
        assertTrue("versionName must be semver-like", Regex("""^\d+\.\d+\.\d+(-.+)?$""").matches(parsed.versionName))
        assertTrue("apkUrl must point to GitHub releases HTTPS .apk", parsed.apkUrl.startsWith("https://github.com/"))
        assertTrue("apkUrl must end with .apk", parsed.apkUrl.endsWith(".apk"))
        assertEquals("SHA-256 must be 64 hex characters", 64, parsed.sha256.length)
        assertTrue("notes must not be blank", parsed.notes.isNotBlank())

        // Existing install already at or above manifest versionCode must NOT prompt an update
        assertNull(AppUpdater.parseReleaseManifest(jsonText, currentVersionCode = parsed.versionCode))
        assertNull(AppUpdater.parseReleaseManifest(jsonText, currentVersionCode = parsed.versionCode + 1))
    }

    @Test
    fun appUpdaterRejectsMalformedInsecureOrTruncatedManifests() {
        val validSha = "a".repeat(64)
        val validJson = """
            {
              "versionCode": 600,
              "versionName": "0.6.0",
              "apkUrl": "https://github.com/vlax03/drift-android/releases/download/v0.6.0/drift-v0.6.0-arm64.apk",
              "sha256": "$validSha",
              "notes": "Release build"
            }
        """.trimIndent()
        val ok = AppUpdater.parseReleaseManifest(validJson, currentVersionCode = 508)
        assertNotNull(ok)
        assertEquals(600, ok!!.versionCode)
        assertEquals(validSha, ok.sha256)

        // Reject HTTP (non-HTTPS) download URL
        val httpJson = validJson.replace("https://", "http://")
        assertNull("Must reject plain HTTP apkUrl", AppUpdater.parseReleaseManifest(httpJson, 508))

        // Reject non-APK URL
        val nonApkJson = validJson.replace(".apk", ".zip")
        assertNull("Must reject non-APK URL", AppUpdater.parseReleaseManifest(nonApkJson, 508))

        // Reject short/corrupt SHA-256
        val badShaJson = validJson.replace(validSha, "deadbeef")
        assertNull("Must reject invalid SHA-256", AppUpdater.parseReleaseManifest(badShaJson, 508))

        // Reject invalid JSON
        assertNull(AppUpdater.parseReleaseManifest("{corrupt", 508))
    }

    @Test
    fun modelCatalogsHaveValidHashesUniquePathsAndMatchBundlerScript() {
        val shaRegex = Regex("^[0-9a-f]{64}$")
        val allAssets = ModelDownloader.STANDARD_ASSETS +
            ModelDownloader.HEAVY_ASR_ASSETS +
            ModelDownloader.SUMMARY_LLM_ASSETS

        // No duplicate relative paths across Standard + Heavy + AI Summary tiers
        assertEquals(
            "Duplicate relativePath detected in model catalogs",
            allAssets.size,
            allAssets.map { it.relativePath }.distinct().size
        )

        allAssets.forEach { asset ->
            assertTrue("Model URL must be HTTPS: ${asset.url}", asset.url.startsWith("https://"))
            assertTrue(
                "Invalid SHA-256 for ${asset.relativePath}: ${asset.expectedSha256}",
                shaRegex.matches(asset.expectedSha256)
            )
            assertTrue("Relative path must not traverse directories", !asset.relativePath.contains(".."))
        }

        // Cross-check scripts/bundle-standard-models.sh 1-to-1 against ModelDownloader.STANDARD_ASSETS
        val scriptFile = File(repoRoot(), "scripts/bundle-standard-models.sh")
        assertTrue("Missing scripts/bundle-standard-models.sh", scriptFile.exists())
        val scriptText = scriptFile.readText()

        val shaLineRegex = Regex("""^([0-9a-f]{64})\s+app/src/main/assets/models_v3/(.+)$""")
        val bundledMap = scriptText.lineSequence()
            .mapNotNull { line ->
                shaLineRegex.matchEntire(line.trim())?.let { m ->
                    m.groupValues[2] to m.groupValues[1]
                }
            }
            .toMap()

        assertEquals(
            "Bundler script asset count must match ModelDownloader.STANDARD_ASSETS",
            ModelDownloader.STANDARD_ASSETS.size,
            bundledMap.size
        )

        ModelDownloader.STANDARD_ASSETS.forEach { asset ->
            assertEquals(
                "SHA-256 mismatch between ModelDownloader and bundle-standard-models.sh for ${asset.relativePath}",
                asset.expectedSha256,
                bundledMap[asset.relativePath]
            )
        }
    }

    @Test
    fun proguardRulesAndBuildConfigProtectReleaseUpgradesAndJni() {
        val root = repoRoot()
        val proguard = File(root, "app/proguard-rules.pro").readText()
        assertTrue("ProGuard must keep sherpa-onnx JNI classes", proguard.contains("com.k2fsa.sherpa.onnx.**"))
        assertTrue("ProGuard must keep LiteRT-LM JNI classes", proguard.contains("com.google.ai.edge.litertlm.**"))
        assertTrue("ProGuard must keep RoomDatabase subclasses", proguard.contains("androidx.room.RoomDatabase"))
        assertTrue("ProGuard must keep Room data entities/DAOs", proguard.contains("com.drift.recorder.data.**"))
        assertTrue("ProGuard must keep sync workers", proguard.contains("com.drift.recorder.sync.**"))
        assertTrue("ProGuard must keep ChargingTranscriptionWorker", proguard.contains("ChargingTranscriptionWorker"))
        assertTrue("ProGuard must keep WorkManager ListenableWorker subclasses", proguard.contains("androidx.work.ListenableWorker"))
        assertTrue("ProGuard must preserve LineNumberTable for diagnostics", proguard.contains("LineNumberTable"))

        val gradle = File(root, "app/build.gradle.kts").readText()
        assertTrue(
            "applicationId must stay permanently locked to com.drift.recorder for in-place upgrades",
            gradle.contains("""applicationId = "com.drift.recorder"""")
        )
        assertTrue("Release build must keep R8 minification enabled", gradle.contains("isMinifyEnabled = true"))
        assertTrue("Release build must keep resource shrinking enabled", gradle.contains("isShrinkResources = true"))
    }
}
