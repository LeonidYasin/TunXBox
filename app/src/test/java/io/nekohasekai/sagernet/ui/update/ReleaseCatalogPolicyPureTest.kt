package io.nekohasekai.sagernet.ui.update

import org.junit.Assert.assertEquals
import org.junit.Test

class ReleaseCatalogPolicyPureTest {

    @Test
    fun deduplicateAndSortOrdersReleasesNewestFirstWithoutJsonDependency() {
        val older = UpdateBuild(
            offer = UpdateOffer(
                ReleaseAsset(
                    name = "TunXBox-1.7.1-rc.218-arm64-v8a.apk",
                    url = "${ReleaseCatalog.REPO}/releases/download/v1.7.0-rc/TunXBox-1.7.1-rc.218-arm64-v8a.apk",
                    size = 1024L,
                ),
            ),
            version = "1.7.1-rc.218",
            versionCode = 50000218L,
            commit = "b".repeat(40),
            abis = setOf("arm64-v8a"),
            sha256 = "a".repeat(64),
        )
        val newer = older.copy(
            offer = UpdateOffer(
                ReleaseAsset(
                    name = "TunXBox-1.7.1-rc.224-arm64-v8a.apk",
                    url = "${ReleaseCatalog.REPO}/releases/download/v1.7.0-rc/TunXBox-1.7.1-rc.224-arm64-v8a.apk",
                    size = 1024L,
                ),
            ),
            version = "1.7.1-rc.224",
            versionCode = 50000224L,
        )
        val dup = older.copy(commit = "d".repeat(40))
        val sorted = UpdateOfferCachePolicy.deduplicateAndSort(listOf(older, newer, dup))
        assertEquals(listOf(50000224L, 50000218L), sorted.map { it.versionCode })
        assertEquals("b".repeat(40), sorted.last().commit)
    }
}
