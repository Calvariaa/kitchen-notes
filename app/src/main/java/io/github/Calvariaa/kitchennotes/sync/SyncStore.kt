package io.github.Calvariaa.kitchennotes.sync

import android.content.Context
import android.util.Log
import io.github.Calvariaa.kitchennotes.data.Paths
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Route B 无状态增量同步的本地存储视图。
 *
 * 复用现有磁盘布局，不改动用户数据目录：
 * - `storeRoot/repo/dishes/<id>.json`
 * - `storeRoot/repo/menus/<id>.json`
 * - `storeRoot/repo/images/<yyyy>/<MM>/<sha8>.<ext>`
 * - `storeRoot/sync_base/{dishes,menus}/<id>.json`（三方合并的共同祖先基线）
 * - `storeRoot/conflicts/`（同字段冲突时的落败版本备份 + `merge.log`）
 */
class SyncStore(val storeRoot: File) {

    constructor(ctx: Context) : this(Paths.root(ctx))

    val repoDir: File = File(storeRoot, "repo")
    val dishesDir: File = File(repoDir, "dishes")
    val menusDir: File = File(repoDir, "menus")
    val imagesDir: File = File(repoDir, "images")
    val baseDishesDir: File = File(storeRoot, "sync_base/dishes")
    val baseMenusDir: File = File(storeRoot, "sync_base/menus")
    val conflictsDir: File = File(storeRoot, "conflicts")

    data class ApplyResult(
        val changed: Boolean,
        val mergedBackJson: String? = null,
        val conflict: ConflictEntry? = null,
    )

    fun isValidId(id: String): Boolean =
        id.isNotBlank() &&
            id.length <= 128 &&
            !id.contains('/') &&
            !id.contains('\\') &&
            !id.contains("..") &&
            id != "." &&
            !id.endsWith(".tmp")

    fun isValidImagePath(relPath: String): Boolean {
        if (!IMAGE_PATH_REGEX.matches(relPath)) return false
        imagesDir.mkdirs()
        val base = runCatching { imagesDir.canonicalPath }.getOrNull() ?: return false
        val target = runCatching { File(repoDir, relPath).canonicalPath }.getOrNull() ?: return false
        return target.startsWith(base + File.separator)
    }

    private fun recordDir(kind: ConflictEntry.Kind): File = when (kind) {
        ConflictEntry.Kind.DISH -> dishesDir
        ConflictEntry.Kind.MENU -> menusDir
    }

    private fun baseDir(kind: ConflictEntry.Kind): File = when (kind) {
        ConflictEntry.Kind.DISH -> baseDishesDir
        ConflictEntry.Kind.MENU -> baseMenusDir
    }

    private fun recordFile(kind: ConflictEntry.Kind, id: String): File =
        File(recordDir(kind), "$id.json")

    private fun baseFile(kind: ConflictEntry.Kind, id: String): File =
        File(baseDir(kind), "$id.json")

    /**
     * 扫描本地菜谱、菜单（包含 `deleted = true` 墓碑）与图片清单。
     */
    fun buildManifest(nodeId: String, name: String, port: Int): SyncManifest {
        val dishes = scanRecords(dishesDir)
        val menus = scanRecords(menusDir)
        val images = scanImages()
        return SyncManifest(
            nodeId = nodeId,
            name = name,
            port = port,
            dishes = dishes,
            menus = menus,
            images = images,
        )
    }

    private fun scanRecords(dir: File): Map<String, RecordMeta> {
        if (!dir.isDirectory) return emptyMap()
        val out = LinkedHashMap<String, RecordMeta>()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return out
        files.sortedBy { it.name }.forEach { f ->
            val id = f.nameWithoutExtension
            if (!isValidId(id)) return@forEach
            val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
            if (ConflictResolver.parseObject(raw) == null) {
                Log.w(TAG, "skip non-JSON record during manifest scan: ${f.name}")
                return@forEach
            }
            val updatedAt = ConflictResolver.updatedAtOf(raw) ?: 0L
            val hash = ConflictResolver.contentHash(raw)
            out[id] = RecordMeta(updatedAt = updatedAt, hash = hash)
        }
        return out
    }

    private fun scanImages(): List<String> {
        if (!imagesDir.isDirectory) return emptyList()
        val repoRootPath = runCatching { repoDir.canonicalFile.toPath() }.getOrNull() ?: return emptyList()
        val out = mutableListOf<String>()
        imagesDir.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".tmp") }
            .forEach { f ->
                val rel = runCatching {
                    repoRootPath.relativize(f.canonicalFile.toPath()).toString().replace('\\', '/')
                }.getOrNull() ?: return@forEach
                if (isValidImagePath(rel)) out += rel
            }
        return out.sorted()
    }

    fun readRecord(kind: ConflictEntry.Kind, id: String): String? {
        if (!isValidId(id)) return null
        val f = recordFile(kind, id)
        if (!f.isFile) return null
        return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun readBase(kind: ConflictEntry.Kind, id: String): String? {
        if (!isValidId(id)) return null
        val f = baseFile(kind, id)
        if (!f.isFile) return null
        return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun writeBase(kind: ConflictEntry.Kind, id: String, raw: String) {
        if (!isValidId(id)) return
        atomicWrite(baseFile(kind, id), raw.toByteArray(Charsets.UTF_8))
    }

    fun baseHash(kind: ConflictEntry.Kind, id: String): String? =
        readBase(kind, id)?.let { ConflictResolver.contentHash(it) }

    fun hasImage(relPath: String): Boolean {
        if (!isValidImagePath(relPath)) return false
        return File(repoDir, relPath).isFile
    }

    fun readImage(relPath: String): ByteArray? {
        if (!isValidImagePath(relPath)) return null
        val f = File(repoDir, relPath)
        if (!f.isFile) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    fun writeImage(relPath: String, bytes: ByteArray): Boolean {
        if (!isValidImagePath(relPath) || bytes.isEmpty()) return false
        val target = File(repoDir, relPath)
        if (target.isFile) return false
        atomicWrite(target, bytes)
        return true
    }

    /**
     * 把对端送来的单条记录合并到本地，并同步更新 `sync_base` 基线。
     *
     * 返回：
     * - `changed`：本地文件是否被更新
     * - `mergedBackJson`：当本地有对端尚未拿到的改动（或合并结果与对端不同）时非空，调用方需要推回给对端
     * - `conflict`：发生自动合并或同字段仲裁时非空
     */
    fun applyIncoming(kind: ConflictEntry.Kind, id: String, remoteRaw: String): ApplyResult {
        if (!isValidId(id)) return ApplyResult(changed = false)
        if (ConflictResolver.parseObject(remoteRaw) == null) return ApplyResult(changed = false)

        val localRaw = readRecord(kind, id)
        if (localRaw == null) {
            atomicWrite(recordFile(kind, id), remoteRaw.toByteArray(Charsets.UTF_8))
            atomicWrite(baseFile(kind, id), remoteRaw.toByteArray(Charsets.UTF_8))
            return ApplyResult(changed = true)
        }

        val localHash = ConflictResolver.contentHash(localRaw)
        val remoteHash = ConflictResolver.contentHash(remoteRaw)
        if (localHash == remoteHash) {
            // 两端内容已经一致，确保基线对齐
            if (baseHash(kind, id) != localHash) {
                atomicWrite(baseFile(kind, id), localRaw.toByteArray(Charsets.UTF_8))
            }
            return ApplyResult(changed = false)
        }

        val baseRaw = readBase(kind, id)
        val baseHash = baseRaw?.let { ConflictResolver.contentHash(it) }

        if (baseHash != null && localHash == baseHash) {
            // 本地未改，对端更新 → 直接快进
            atomicWrite(recordFile(kind, id), remoteRaw.toByteArray(Charsets.UTF_8))
            atomicWrite(baseFile(kind, id), remoteRaw.toByteArray(Charsets.UTF_8))
            return ApplyResult(changed = true)
        }

        if (baseHash != null && remoteHash == baseHash) {
            // 对端落后于本机基线，本机已有新改动 → 保留本机并提示推回对端
            return ApplyResult(changed = false, mergedBackJson = localRaw)
        }

        // 双方并发修改：走字段级三方合并（含确定性对称 tie-break）
        val three = runCatching {
            ConflictResolver.mergeThreeWay(localRaw, baseRaw, remoteRaw)
        }.getOrNull()

        if (three != null) {
            val finalText = three.text
            val finalHash = ConflictResolver.contentHash(finalText)
            var backupName: String? = null
            if (three.conflicts.isNotEmpty()) {
                val loserRaw = if (three.theirsNewer) localRaw else remoteRaw
                backupName = backupConflict(kind, id, loserRaw, three)
            } else if (three.autoMerged.isNotEmpty()) {
                appendMergeLog(kind, id, three, backupName = null)
            }

            atomicWrite(recordFile(kind, id), finalText.toByteArray(Charsets.UTF_8))
            atomicWrite(baseFile(kind, id), finalText.toByteArray(Charsets.UTF_8))

            val entry = if (three.conflicts.isNotEmpty() || three.autoMerged.isNotEmpty()) {
                ConflictEntry(
                    kind = kind,
                    id = id,
                    fields = three.conflicts,
                    autoMerged = three.autoMerged,
                    backupName = backupName,
                )
            } else {
                null
            }
            return ApplyResult(
                changed = finalHash != localHash,
                mergedBackJson = if (finalHash != remoteHash) finalText else null,
                conflict = entry,
            )
        }

        // 兜底：本地 JSON 本身损坏而无法三方解析时，按 updatedAt 取新并备份另一侧
        val localAt = ConflictResolver.updatedAtOf(localRaw) ?: -1L
        val remoteAt = ConflictResolver.updatedAtOf(remoteRaw) ?: -1L
        val keepRemote = if (remoteAt != localAt) remoteAt > localAt else remoteRaw > localRaw
        val winner = if (keepRemote) remoteRaw else localRaw
        val loser = if (keepRemote) localRaw else remoteRaw
        val stamp = LocalDateTime.now().format(STAMP_FMT)
        conflictsDir.mkdirs()
        val backupName = "$id-$stamp.json"
        atomicWrite(File(conflictsDir, backupName), loser.toByteArray(Charsets.UTF_8))
        atomicWrite(recordFile(kind, id), winner.toByteArray(Charsets.UTF_8))
        atomicWrite(baseFile(kind, id), winner.toByteArray(Charsets.UTF_8))
        val winnerHash = ConflictResolver.contentHash(winner)
        return ApplyResult(
            changed = winnerHash != localHash,
            mergedBackJson = if (winnerHash != remoteHash) winner else null,
            conflict = ConflictEntry(
                kind = kind,
                id = id,
                fields = listOf("*"),
                autoMerged = emptyList(),
                backupName = backupName,
            ),
        )
    }

    private fun backupConflict(
        kind: ConflictEntry.Kind,
        id: String,
        loserRaw: String,
        three: ConflictResolver.ThreeWay,
    ): String {
        val stamp = LocalDateTime.now().format(STAMP_FMT)
        conflictsDir.mkdirs()
        val backupName = "$id-$stamp.json"
        atomicWrite(File(conflictsDir, backupName), loserRaw.toByteArray(Charsets.UTF_8))
        appendMergeLog(kind, id, three, backupName)
        return backupName
    }

    private fun appendMergeLog(
        kind: ConflictEntry.Kind,
        id: String,
        three: ConflictResolver.ThreeWay,
        backupName: String?,
    ) {
        runCatching {
            conflictsDir.mkdirs()
            val stamp = LocalDateTime.now().format(STAMP_FMT)
            val label = if (kind == ConflictEntry.Kind.DISH) "dishes" else "menus"
            File(conflictsDir, "merge.log").appendText(
                "$stamp $label/$id.json autoMerged=${three.autoMerged} conflicts=${three.conflicts} " +
                    "resolved=${three.merged} backup=${backupName ?: "-"}\n",
            )
        }
    }

    fun countFiles(dir: File): Int = runCatching {
        if (!dir.exists()) -1 else dir.walkTopDown().count { it.isFile && !it.name.endsWith(".tmp") }
    }.getOrDefault(-1)

    fun baseCounts(): Pair<Int, Int> = countFiles(baseDishesDir) to countFiles(baseMenusDir)

    private fun atomicWrite(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private companion object {
        const val TAG = "SyncStore"
        val IMAGE_PATH_REGEX = Regex("""^images/\d{4}/\d{2}/[a-zA-Z0-9._-]+$""")
        val STAMP_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
