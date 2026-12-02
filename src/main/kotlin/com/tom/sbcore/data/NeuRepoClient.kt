package com.tom.sbcore.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.tom.sbcore.storage.VersionedJsonStore
import java.io.BufferedInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream

data class NeuSyncManifest(
    val schemaVersion: Int = 1,
    val upstreamSha: String = "",
    val updatedAt: String = "",
    val totalItems: Int = 0,
    val files: Map<String, String> = emptyMap()
)

data class NeuLocalCacheMeta(
    val schemaVersion: Int = 1,
    val upstreamSha: String = "",
    val lastCheckEpochMs: Long = 0L,
    val files: Map<String, String> = emptyMap()
)

data class NeuManifestDiff(
    val toDownload: List<String>,
    val toDelete: List<String>,
    val totalRemote: Int
)

data class NeuSyncResult(
    val ok: Boolean,
    val updated: Boolean,
    val itemCount: Int,
    val mode: String,
    val message: String
)

// Client de synchronisation differentielle des items SkyBlock sans limite d'API GitHub
object NeuRepoClient {
    const val DEFAULT_CHECK_INTERVAL_MS = 6L * 3600L * 1000L
    const val DIFFERENTIAL_FILE_THRESHOLD = 120

    private const val MIRROR_MANIFEST_URL = "https://raw.githubusercontent.com/TomVernierFetu/sb-skyblock-data/main/manifest.json"
    private const val MIRROR_RAW_ITEM_BASE = "https://raw.githubusercontent.com/TomVernierFetu/sb-skyblock-data/main/items/"
    private const val MIRROR_ZIP_URL = "https://github.com/TomVernierFetu/sb-skyblock-data/releases/download/latest-snapshot/neu-items.zip"
    private const val UPSTREAM_ZIP_URL = "https://github.com/NotEnoughUpdates/NotEnoughUpdates-REPO/archive/refs/heads/master.zip"

    fun parseManifest(raw: String): NeuSyncManifest? = runCatching {
        val obj = JsonParser.parseString(raw).asJsonObject
        val schema = obj.get("schemaVersion")?.asInt ?: 1
        val sha = obj.get("upstreamSha")?.asString ?: ""
        val updatedAt = obj.get("updatedAt")?.asString ?: ""
        val total = obj.get("totalItems")?.asInt ?: 0
        val filesMap = LinkedHashMap<String, String>()
        obj.getAsJsonObject("files")?.entrySet()?.forEach { (k, v) ->
            if (k.endsWith(".json") && !k.contains('/')) {
                filesMap[k] = v.asString
            }
        }
        if (filesMap.isEmpty()) return@runCatching null
        NeuSyncManifest(schema, sha, updatedAt, if (total > 0) total else filesMap.size, filesMap)
    }.getOrNull()

    fun readLocalMeta(metaFile: Path): NeuLocalCacheMeta = runCatching {
        if (!Files.exists(metaFile)) return@runCatching NeuLocalCacheMeta()
        val obj = JsonParser.parseString(Files.readString(metaFile, StandardCharsets.UTF_8)).asJsonObject
        val schema = obj.get("schemaVersion")?.asInt ?: 1
        val sha = obj.get("upstreamSha")?.asString ?: ""
        val lastCheck = obj.get("lastCheckEpochMs")?.asLong ?: 0L
        val filesMap = LinkedHashMap<String, String>()
        obj.getAsJsonObject("files")?.entrySet()?.forEach { (k, v) ->
            if (k.endsWith(".json") && !k.contains('/')) {
                filesMap[k] = v.asString
            }
        }
        NeuLocalCacheMeta(schema, sha, lastCheck, filesMap)
    }.getOrElse { NeuLocalCacheMeta() }

    fun writeLocalMeta(metaFile: Path, meta: NeuLocalCacheMeta) {
        val obj = JsonObject().apply {
            addProperty("schemaVersion", meta.schemaVersion)
            addProperty("upstreamSha", meta.upstreamSha)
            addProperty("lastCheckEpochMs", meta.lastCheckEpochMs)
            val filesObj = JsonObject()
            for ((k, v) in meta.files) {
                filesObj.addProperty(k, v)
            }
            add("files", filesObj)
        }
        VersionedJsonStore.writeAtomic(metaFile, obj.toString())
    }

    fun shouldCheckSync(
        meta: NeuLocalCacheMeta,
        nowMs: Long,
        force: Boolean,
        intervalMs: Long = DEFAULT_CHECK_INTERVAL_MS
    ): Boolean {
        if (force) return true
        if (meta.files.isEmpty() || meta.upstreamSha.isEmpty()) return true
        return (nowMs - meta.lastCheckEpochMs) >= intervalMs
    }

    fun computeManifestDiff(
        localFiles: Map<String, String>,
        remoteFiles: Map<String, String>,
        itemsDir: Path
    ): NeuManifestDiff {
        val toDownload = ArrayList<String>()
        for ((name, remoteHash) in remoteFiles) {
            val localHash = localFiles[name]
            val exists = Files.isRegularFile(itemsDir.resolve(name))
            if (!exists || localHash == null || localHash != remoteHash) {
                toDownload.add(name)
            }
        }

        val toDeleteSet = LinkedHashSet<String>()
        for (name in localFiles.keys) {
            if (!remoteFiles.containsKey(name)) {
                toDeleteSet.add(name)
            }
        }
        if (Files.isDirectory(itemsDir)) {
            runCatching {
                Files.list(itemsDir).use { stream ->
                    stream.forEach { path ->
                        val fname = path.fileName.toString()
                        if (fname.endsWith(".json") && !remoteFiles.containsKey(fname)) {
                            toDeleteSet.add(fname)
                        }
                    }
                }
            }
        }
        return NeuManifestDiff(toDownload, toDeleteSet.toList(), remoteFiles.size)
    }

    // Extrait items/*.json ou */items/*.json et supprime les anciens fichiers obsoletes
    fun extractItemsZip(zis: ZipInputStream, targetItemsDir: Path): Set<String> {
        Files.createDirectories(targetItemsDir)
        val seenFiles = HashSet<String>()
        var entry = zis.nextEntry
        while (entry != null) {
            val name = entry.name
            val fileName = when {
                name.startsWith("items/") -> name.removePrefix("items/")
                name.contains("/items/") -> name.substringAfter("/items/")
                else -> ""
            }
            if (!entry.isDirectory && fileName.endsWith(".json") && !fileName.contains('/')) {
                seenFiles.add(fileName)
                Files.write(targetItemsDir.resolve(fileName), zis.readAllBytes())
            }
            entry = zis.nextEntry
        }
        if (seenFiles.isNotEmpty() && Files.isDirectory(targetItemsDir)) {
            Files.list(targetItemsDir).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".json") }.forEach { existing ->
                    if (!seenFiles.contains(existing.fileName.toString())) {
                        Files.deleteIfExists(existing)
                    }
                }
            }
        }
        return seenFiles
    }

    fun countLocalItems(itemsDir: Path): Int {
        if (!Files.isDirectory(itemsDir)) return 0
        return runCatching {
            Files.list(itemsDir).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".json") }.count().toInt()
            }
        }.getOrDefault(0)
    }

    fun syncWithMirror(
        targetItemsDir: Path,
        metaFile: Path,
        force: Boolean,
        onStatus: ((String) -> Unit)? = null
    ): NeuSyncResult {
        Files.createDirectories(targetItemsDir)
        val now = System.currentTimeMillis()
        val prevMeta = readLocalMeta(metaFile)
        val existingCount = countLocalItems(targetItemsDir)

        if (!shouldCheckSync(prevMeta, now, force) && existingCount > 0) {
            return NeuSyncResult(
                ok = true,
                updated = false,
                itemCount = existingCount,
                mode = "cached",
                message = "$existingCount items ready"
            )
        }

        val manifestRaw = fetchText(MIRROR_MANIFEST_URL)
        val manifest = manifestRaw?.let(::parseManifest)

        if (manifest == null) {
            // Fallback: si le miroir est inaccessible, on conserve le cache existant ou on tente l'archive NEU amont
            if (existingCount > 0) {
                return NeuSyncResult(true, false, existingCount, "offline-cached", "Mirror offline, kept $existingCount items")
            }
            onStatus?.invoke("Downloading NEU Repo...")
            val seen = downloadAndExtractZip(UPSTREAM_ZIP_URL, targetItemsDir)
            if (seen.isNotEmpty()) {
                writeLocalMeta(metaFile, NeuLocalCacheMeta(1, "", now, emptyMap()))
                return NeuSyncResult(true, true, seen.size, "upstream-zip", "${seen.size} items downloaded")
            }
            return NeuSyncResult(false, false, 0, "error", "Offline (no cached NEU repo)")
        }

        val diff = computeManifestDiff(prevMeta.files, manifest.files, targetItemsDir)
        if (diff.toDownload.isEmpty() && diff.toDelete.isEmpty()) {
            writeLocalMeta(
                metaFile,
                NeuLocalCacheMeta(1, manifest.upstreamSha, now, manifest.files)
            )
            return NeuSyncResult(true, false, existingCount, "up-to-date", "Up to date ($existingCount items)")
        }

        val useIncremental = existingCount > 0 && diff.toDownload.size <= DIFFERENTIAL_FILE_THRESHOLD
        if (useIncremental) {
            onStatus?.invoke("Updating ${diff.toDownload.size} changed NEU item(s)...")
            var allOk = true
            for (fileName in diff.toDownload) {
                val content = fetchText("$MIRROR_RAW_ITEM_BASE$fileName")
                if (content == null) {
                    allOk = false
                    break
                }
                Files.writeString(targetItemsDir.resolve(fileName), content, StandardCharsets.UTF_8)
            }
            if (allOk) {
                for (oldFile in diff.toDelete) {
                    Files.deleteIfExists(targetItemsDir.resolve(oldFile))
                }
                writeLocalMeta(
                    metaFile,
                    NeuLocalCacheMeta(1, manifest.upstreamSha, now, manifest.files)
                )
                val count = countLocalItems(targetItemsDir)
                return NeuSyncResult(
                    ok = true,
                    updated = true,
                    itemCount = count,
                    mode = "incremental",
                    message = "Synced ${diff.toDownload.size} modified / ${diff.toDelete.size} removed"
                )
            }
        }

        // Premier telechargement complet (1 seul zip rapide) ou delta massif (> 120 fichiers)
        onStatus?.invoke("Downloading SkyBlock snapshot...")
        var seen = downloadAndExtractZip(MIRROR_ZIP_URL, targetItemsDir)
        if (seen.isEmpty()) {
            seen = downloadAndExtractZip(UPSTREAM_ZIP_URL, targetItemsDir)
        }
        if (seen.isNotEmpty()) {
            val savedHashes = manifest.files.filterKeys { seen.contains(it) }
            writeLocalMeta(
                metaFile,
                NeuLocalCacheMeta(1, manifest.upstreamSha, now, savedHashes)
            )
            return NeuSyncResult(true, true, seen.size, "zip", "Downloaded ${seen.size} items")
        }

        return if (existingCount > 0) {
            NeuSyncResult(true, false, existingCount, "cached-fallback", "Kept $existingCount cached items")
        } else {
            NeuSyncResult(false, false, 0, "error", "Failed to download SkyBlock items")
        }
    }

    private fun downloadAndExtractZip(zipUrl: String, targetItemsDir: Path): Set<String> = runCatching {
        val conn = URI(zipUrl).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "sb-core-DataSync/1.0")
        if (conn.responseCode != 200) return emptySet()
        ZipInputStream(BufferedInputStream(conn.inputStream)).use { zis ->
            extractItemsZip(zis, targetItemsDir)
        }
    }.getOrElse { emptySet() }

    private fun fetchText(url: String): String? = runCatching {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 8000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "sb-core-DataSync/1.0")
        if (conn.responseCode != 200) return null
        conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }.getOrNull()
}
