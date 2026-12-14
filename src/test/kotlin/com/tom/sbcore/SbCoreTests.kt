package com.tom.sbcore

import com.tom.sbcore.data.NeuLocalCacheMeta
import com.tom.sbcore.data.NeuRepoClient
import com.tom.sbcore.storage.VersionedJsonStore
import com.tom.sbcore.updater.GitHubModUpdater
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SbCoreTests {

    @Test
    fun `manifest diff detects added, modified, removed, and missing-on-disk items accurately`() {
        val itemsDir = Files.createTempDirectory("sbcore-diff-test")
        Files.writeString(itemsDir.resolve("UNCHANGED.json"), "{}")
        Files.writeString(itemsDir.resolve("MODIFIED.json"), "{}")
        Files.writeString(itemsDir.resolve("OBSOLETE.json"), "{}")
        // MISSING_DISK is in localFiles map but absent from itemsDir

        val localFiles = mapOf(
            "UNCHANGED.json" to "aaaa1111",
            "MODIFIED.json" to "oldhash00",
            "MISSING_DISK.json" to "samehash",
            "OBSOLETE.json" to "del12345"
        )
        val remoteFiles = mapOf(
            "UNCHANGED.json" to "aaaa1111",
            "MODIFIED.json" to "newhash99",
            "MISSING_DISK.json" to "samehash",
            "BRAND_NEW.json" to "fresh777"
        )

        val diff = NeuRepoClient.computeManifestDiff(localFiles, remoteFiles, itemsDir)
        assertEquals(setOf("MODIFIED.json", "MISSING_DISK.json", "BRAND_NEW.json"), diff.toDownload.toSet())
        assertEquals(listOf("OBSOLETE.json"), diff.toDelete)
        assertEquals(4, diff.totalRemote)
    }

    @Test
    fun `extractItemsZip handles mirror root layout and cleans deleted items`() {
        val itemsDir = Files.createTempDirectory("sbcore-zip-test")
        Files.writeString(itemsDir.resolve("OLD_STALE.json"), "{}")

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("items/DRILL_1.json"))
            zos.write("""{"internalname":"DRILL_1"}""".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("items/sub/ignored.json"))
            zos.write("""{}""".toByteArray())
            zos.closeEntry()
        }

        val seen = ZipInputStream(ByteArrayInputStream(baos.toByteArray())).use { zis ->
            NeuRepoClient.extractItemsZip(zis, itemsDir)
        }

        assertEquals(setOf("DRILL_1.json"), seen)
        assertTrue(Files.isRegularFile(itemsDir.resolve("DRILL_1.json")))
        assertFalse(Files.exists(itemsDir.resolve("OLD_STALE.json")))
        assertFalse(Files.exists(itemsDir.resolve("ignored.json")))
    }

    @Test
    fun `manifest parsing, meta persistence, and cooldown logic work`() {
        val rawManifest = """{"schemaVersion":1,"upstreamSha":"deadbeef","updatedAt":"2026-12-02T20:00:00Z","totalItems":1,"files":{"HYPERION.json":"0123abcd"}}"""
        val parsed = NeuRepoClient.parseManifest(rawManifest)
        assertNotNull(parsed)
        assertEquals("deadbeef", parsed.upstreamSha)
        assertEquals("0123abcd", parsed.files["HYPERION.json"])

        val dir = Files.createTempDirectory("sbcore-meta-test")
        val metaFile = dir.resolve(".neu_manifest_cache.json")
        val meta = NeuLocalCacheMeta(1, "deadbeef", 1_750_000_000_000L, parsed.files)
        NeuRepoClient.writeLocalMeta(metaFile, meta)
        assertEquals(meta, NeuRepoClient.readLocalMeta(metaFile))

        assertFalse(NeuRepoClient.shouldCheckSync(meta, 1_750_000_050_000L, force = false))
        assertTrue(NeuRepoClient.shouldCheckSync(meta, 1_750_000_050_000L, force = true))
        assertTrue(NeuRepoClient.shouldCheckSync(meta, 1_750_000_000_000L + NeuRepoClient.DEFAULT_CHECK_INTERVAL_MS, force = false))
    }

    @Test
    fun `VersionedJsonStore writes atomically and backs up corrupt json`() {
        val dir = Files.createTempDirectory("sbcore-store-test")
        val target = dir.resolve("sample.json")
        VersionedJsonStore.writeAtomic(target, """{"ok":true}""")
        assertEquals("""{"ok":true}""", Files.readString(target))

        Files.writeString(target, "{ invalid")
        val value = VersionedJsonStore.readOrBackup(target, { raw ->
            if (raw.contains("ok")) "OK" else null
        }) { "DEFAULT" }
        assertEquals("DEFAULT", value)
        assertTrue(Files.exists(dir.resolve("sample.json.corrupt.bak")))
    }

    @Test
    fun `GitHubModUpdater semver comparison handles beta and stable tags`() {
        assertTrue(GitHubModUpdater.compareSemver("v1.8.0-beta.2", "1.8.0-beta.1+26.2") > 0)
        assertTrue(GitHubModUpdater.compareSemver("v1.8.0", "1.8.0-beta.2+26.2") > 0)
        assertEquals(0, GitHubModUpdater.compareSemver("v1.8.0+26.2", "1.8.0"))
    }

    @Test
    fun `GitHubModUpdater selectJarAsset never falls back to mismatched MC version`() {
        val json262Only = com.google.gson.JsonParser.parseString(
            """{"assets":[{"name":"skykit-1.2.0-beta.3+26.2.jar"}]}"""
        ).asJsonObject
        assertNotNull(GitHubModUpdater.selectJarAsset(json262Only, "26.2"))
        assertNull(GitHubModUpdater.selectJarAsset(json262Only, "26.3"))

        val jsonBoth = com.google.gson.JsonParser.parseString(
            """{"assets":[{"name":"skykit-1.2.0-beta.4+26.2.jar"},{"name":"skykit-1.2.0-beta.4+26.3.jar"}]}"""
        ).asJsonObject
        assertEquals("skykit-1.2.0-beta.4+26.3.jar", GitHubModUpdater.selectJarAsset(jsonBoth, "26.3")?.get("name")?.asString)
        assertEquals("skykit-1.2.0-beta.4+26.2.jar", GitHubModUpdater.selectJarAsset(jsonBoth, "26.2")?.get("name")?.asString)
    }
}
