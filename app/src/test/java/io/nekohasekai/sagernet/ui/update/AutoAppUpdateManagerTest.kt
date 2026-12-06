package io.nekohasekai.sagernet.ui.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoAppUpdateManagerTest {

    @Test fun checkIsDueWhenNeverCheckedOrAfterOneHourOrClockRollback() {
        assertTrue(AutoAppUpdatePolicy.isCheckDue(0L, 1_000_000L))
        assertFalse(AutoAppUpdatePolicy.isCheckDue(1_000_000L, 1_000_000L + 59L * 60L * 1000L))
        assertTrue(AutoAppUpdatePolicy.isCheckDue(1_000_000L, 1_000_000L + 60L * 60L * 1000L))
        assertTrue(AutoAppUpdatePolicy.isCheckDue(2_000_000L, 1_000_000L))
    }

    @Test fun defaultChannelMatchesBuildFlavor() {
        assertEquals(UpdateChannel.TEST, AutoAppUpdatePolicy.defaultChannel(previewBuild = true))
        assertEquals(UpdateChannel.STABLE, AutoAppUpdatePolicy.defaultChannel(previewBuild = false))
    }

    @Test fun updateBuildAndProgressCalculationsAreSafe() {
        val original = AutoUpdateSnapshot(
            phase = AutoUpdatePhase.READY,
            channel = UpdateChannel.TEST,
            checkedAtMs = 1_700_000_000_000L,
            version = "1.7.0-rc.190",
            versionCode = 49000190L,
            apkName = "TunXBox-1.7.0-rc.190-arm64.apk",
            apkUrl = "https://github.com/LeonidYasin/TunXBox/releases/download/v1.7.0-rc/TunXBox-1.7.0-rc.190-arm64.apk",
            apkSize = 16_000_000L,
            commit = "a".repeat(40),
            abis = setOf("arm64-v8a"),
            sha256 = "b".repeat(64),
            downloadedBytes = 8_000_000L,
            totalBytes = 16_000_000L,
            readyFilePath = "/data/user/0/com.tunxbox.app/cache/updates/TunXBox-1.7.0-rc.190-arm64.apk",
        )
        assertEquals(50, original.progressPercent())
        assertTrue(original.hasNewerVersion(49000189L))
        assertFalse(original.hasNewerVersion(49000190L))
        val build = original.toUpdateBuild()
        assertNotNull(build)
        assertEquals(49000190L, build!!.versionCode)
        assertEquals("a".repeat(40), build.commit)
    }

    @Test fun sanitizeDowngradesInstalledOrMissingReadyApk() {
        val ready = AutoUpdateSnapshot(
            phase = AutoUpdatePhase.READY,
            channel = UpdateChannel.TEST,
            version = "1.7.0-rc.190",
            versionCode = 49000190L,
            apkName = "a.apk",
            apkUrl = "https://github.com/LeonidYasin/TunXBox/releases/download/v1.7.0-rc/a.apk",
            apkSize = 100L,
            commit = "a".repeat(40),
            abis = setOf("arm64-v8a"),
            sha256 = "b".repeat(64),
            readyFilePath = "/cache/updates/a.apk",
        )
        val alreadyInstalled = AutoAppUpdatePolicy.sanitizeLoadedSnapshot(
            snapshot = ready,
            currentVersionCode = 49000190L,
            readyFileExists = { true },
        )
        assertEquals(AutoUpdatePhase.UP_TO_DATE, alreadyInstalled.phase)
        assertEquals("", alreadyInstalled.readyFilePath)

        val missingCache = AutoAppUpdatePolicy.sanitizeLoadedSnapshot(
            snapshot = ready,
            currentVersionCode = 49000189L,
            readyFileExists = { false },
        )
        assertEquals(AutoUpdatePhase.AVAILABLE, missingCache.phase)
        assertEquals("", missingCache.readyFilePath)
    }

    @Test fun incompleteMetadataDoesNotProduceUpdateBuild() {
        val empty = AutoUpdateSnapshot(phase = AutoUpdatePhase.READY, version = "1.7.0", versionCode = 100L)
        assertNull(empty.toUpdateBuild())
    }
}
