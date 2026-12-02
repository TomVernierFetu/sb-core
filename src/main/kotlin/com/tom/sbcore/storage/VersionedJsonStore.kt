package com.tom.sbcore.storage

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

// Lecture/ecriture JSON atomique avec sauvegarde .corrupt.bak en cas d'erreur
object VersionedJsonStore {

    fun writeAtomic(target: Path, jsonContent: String) {
        val parent = target.parent ?: return
        Files.createDirectories(parent)
        val tmp = parent.resolve("${target.fileName}.tmp")
        Files.writeString(tmp, jsonContent, StandardCharsets.UTF_8)
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun backupCorrupt(target: Path) {
        runCatching {
            if (!Files.exists(target)) return
            val parent = target.parent ?: return
            val bak = parent.resolve("${target.fileName}.corrupt.bak")
            Files.move(target, bak, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    inline fun <T> readOrBackup(target: Path, parser: (String) -> T?, defaultValue: () -> T): T {
        if (!Files.exists(target)) return defaultValue()
        val parsed = runCatching {
            val raw = Files.readString(target, StandardCharsets.UTF_8)
            parser(raw)
        }.getOrNull()
        if (parsed == null) {
            backupCorrupt(target)
            return defaultValue()
        }
        return parsed
    }
}
