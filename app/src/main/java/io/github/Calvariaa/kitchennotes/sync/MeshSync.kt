package io.github.Calvariaa.kitchennotes.sync

import android.content.Context
import android.util.Log
import io.github.Calvariaa.kitchennotes.data.MeshGroup
import io.github.Calvariaa.kitchennotes.data.Peer
import io.github.Calvariaa.kitchennotes.data.SettingsStore
import io.github.Calvariaa.kitchennotes.data.UserIdentity
import io.github.Calvariaa.kitchennotes.diag.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Route B 无状态 P2P 增量同步引擎。
 *
 * 每个对端同步流程（串行遍历在线节点，**绝不在持有 `SyncLock.mutex` 时发网络请求**）：
 *  1. `GET  /sync/manifest` 拿到对端的 `{dishes, menus, images}` 清单与内容哈希；
 *  2. 持 `SyncLock.mutex` 读取本机清单与 `sync_base` 基线哈希后立即释放锁；
 *  3. 同步缺失图片（`/sync/image` GET/POST，内容寻址不可变）；
 *  4. 拉取本机缺失或并发修改的菜谱/菜单（`POST /sync/records/fetch`），
 *     持锁调用 `SyncStore.applyIncoming` 做三方合并；
 *  5. 推送对端缺失/落后的记录与刚产生的合并结果（`POST /sync/records/push`），
 *     持锁对齐 `sync_base` 或合并对端回传的 `merged`；
 *  6. 刷新对端名册（`GET /mesh/info`），并清理可能混入的 `selfNodeId`。
 */
class MeshSync(
    private val syncStore: SyncStore,
    private val peers: PeerRegistry,
    private val api: MeshApi,
    private val myPortProvider: () -> Int,
    private val lanDiscovery: LanDiscovery? = null,
) {
    constructor(
        ctx: Context,
        settings: SettingsStore,
        syncStore: SyncStore,
        peers: PeerRegistry,
        lanDiscovery: LanDiscovery,
    ) : this(
        syncStore = syncStore,
        peers = peers,
        api = MeshApi(settings),
        myPortProvider = { settings.get().serverPort },
        lanDiscovery = lanDiscovery,
    )

    @Volatile
    private var lastRediscoverAt = 0L

    private class Outcome(
        val pulled: Int,
        val pushed: Int,
        val report: ConflictReport,
    )

    suspend fun syncAll(
        identity: UserIdentity,
        group: MeshGroup,
        selfNodeId: String,
        silent: Boolean = true,
    ): SyncResult = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        DiagLog.i(TAG, "syncAll 开始 silent=$silent self=${selfNodeId.take(24)} group=${group.name}")

        var targets = peers.all().filter { it.nodeId != selfNodeId && it.address.isNotBlank() }
        if (targets.isEmpty() && lanDiscovery != null) {
            rediscoverAndUpdatePeers(group, selfNodeId)
            targets = peers.all().filter { it.nodeId != selfNodeId && it.address.isNotBlank() }
        }
        DiagLog.i(
            TAG,
            "syncAll 目标 ${targets.size} 个: " +
                targets.joinToString(", ") { "${it.name.ifBlank { "?" }}@${it.address}" },
        )
        if (targets.isEmpty()) {
            DiagLog.w(TAG, "syncAll 没有可同步的对端（名册为空或地址缺失）")
            return@withContext SyncResult(parts = listOf(SyncPart.COMMITTED_LOCAL))
        }

        var pulledTotal = 0
        var pushedTotal = 0
        val entries = LinkedHashMap<String, ConflictEntry>()
        var unresolved = 0
        var reachable = 0
        var lastError: SyncError? = null
        val unreachablePeers = mutableListOf<Peer>()
        val syncedNodeIds = HashSet<String>()

        suspend fun attemptPeer(peer: Peer): Boolean {
            val outcome = runCatching { syncOne(identity, group, selfNodeId, peer) }
                .onFailure { t ->
                    Log.w(TAG, "sync with ${peer.address} failed", t)
                    DiagLog.e(
                        TAG,
                        "sync 对端 ${peer.name.ifBlank { peer.nodeId.take(12) }}@${peer.address} 失败",
                        t,
                    )
                    lastError = (t as? SyncError) ?: SyncError(SyncError.Kind.UNREACHABLE, t.message)
                }
                .getOrNull()

            if (outcome == null) {
                peers.markSynced(peer.nodeId, false)
                return false
            }

            reachable++
            syncedNodeIds += peer.nodeId
            pulledTotal += outcome.pulled
            pushedTotal += outcome.pushed
            outcome.report.entries.forEach { e ->
                val key = "${e.kind}/${e.id}"
                val prev = entries[key]
                entries[key] = if (prev == null) e else prev.copy(
                    fields = (prev.fields + e.fields).distinct(),
                    autoMerged = (prev.autoMerged + e.autoMerged).distinct(),
                    backupName = prev.backupName ?: e.backupName,
                )
            }
            unresolved += outcome.report.unresolved
            return true
        }

        for (peer in targets) {
            if (!attemptPeer(peer)) {
                unreachablePeers += peer
            }
        }

        // 有失联对端时自动重扫局域网，按 groupTag / nodeId 修复 DHCP 漂移后的新 IP
        if (unreachablePeers.isNotEmpty() && lanDiscovery != null) {
            val updated = rediscoverAndUpdatePeers(group, selfNodeId)
            val oldAddrs = targets.associate { it.nodeId to it.address }
            for (peer in updated) {
                if (peer.nodeId !in syncedNodeIds && peer.address.isNotBlank() &&
                    (oldAddrs[peer.nodeId] != peer.address || peer.nodeId !in oldAddrs)
                ) {
                    attemptPeer(peer)
                }
            }
        }

        DiagLog.i(
            TAG,
            "syncAll 结束 用时 ${System.currentTimeMillis() - startedAt}ms " +
                "可达=$reachable/${targets.size} 拉取=$pulledTotal 推送=$pushedTotal 冲突=${entries.size}/$unresolved",
        )

        if (reachable == 0) {
            if (!silent) {
                throw lastError ?: SyncError(SyncError.Kind.UNREACHABLE)
            }
            return@withContext SyncResult(parts = listOf(SyncPart.COMMITTED_LOCAL))
        }

        val report = ConflictReport(entries = entries.values.toList(), unresolved = unresolved)
        val parts = buildList {
            if (pulledTotal > 0) add(SyncPart.PULLED)
            if (report.entries.isNotEmpty() || report.unresolved > 0) add(SyncPart.CONFLICTS)
            if (pushedTotal > 0) add(SyncPart.PUSHED)
            if (isEmpty()) add(SyncPart.UP_TO_DATE)
        }
        SyncResult(
            pushedCommits = pushedTotal,
            pulledCommits = pulledTotal,
            conflictsResolved = report.entries.size,
            parts = parts,
            peersReached = reachable,
            conflictReport = report,
        )
    }

    private suspend fun syncOne(
        identity: UserIdentity,
        group: MeshGroup,
        selfNodeId: String,
        peer: Peer,
    ): Outcome {
        val myPort = myPortProvider()
        val peerLabel = peer.name.ifBlank { peer.nodeId.take(12) }

        // 1. 拉对端清单（纯网络，不持锁）
        val remoteManifest = api.manifest(peer, identity, group.secret, myPort)

        // 2. 持锁读取本机清单 + base 哈希快照后立即释放
        lateinit var localManifest: SyncManifest
        val dishBases = HashMap<String, String?>()
        val menuBases = HashMap<String, String?>()
        SyncLock.mutex.withLock {
            localManifest = syncStore.buildManifest(selfNodeId, identity.name, myPort)
            (localManifest.dishes.keys + remoteManifest.dishes.keys).forEach { id ->
                dishBases[id] = syncStore.baseHash(ConflictEntry.Kind.DISH, id)
            }
            (localManifest.menus.keys + remoteManifest.menus.keys).forEach { id ->
                menuBases[id] = syncStore.baseHash(ConflictEntry.Kind.MENU, id)
            }
        }

        // 3. 比对差异（全部纯内存运算）
        val localImgSet = localManifest.images.toHashSet()
        val remoteImgSet = remoteManifest.images.toHashSet()
        val imagesToPull = remoteManifest.images.filterNot { it in localImgSet }
        val imagesToPush = localManifest.images.filterNot { it in remoteImgSet }

        val dishesToFetch = mutableListOf<String>()
        val dishesToPush = mutableListOf<String>()
        val dishesToAlignBase = mutableListOf<String>()
        classifyRecords(
            local = localManifest.dishes,
            remote = remoteManifest.dishes,
            bases = dishBases,
            toFetch = dishesToFetch,
            toPush = dishesToPush,
            toAlignBase = dishesToAlignBase,
        )

        val menusToFetch = mutableListOf<String>()
        val menusToPush = mutableListOf<String>()
        val menusToAlignBase = mutableListOf<String>()
        classifyRecords(
            local = localManifest.menus,
            remote = remoteManifest.menus,
            bases = menuBases,
            toFetch = menusToFetch,
            toPush = menusToPush,
            toAlignBase = menusToAlignBase,
        )

        // 仅对齐基线（双方已经一致，只是本地缺 base 文件）
        if (dishesToAlignBase.isNotEmpty() || menusToAlignBase.isNotEmpty()) {
            SyncLock.mutex.withLock {
                dishesToAlignBase.forEach { id ->
                    syncStore.readRecord(ConflictEntry.Kind.DISH, id)?.let {
                        syncStore.writeBase(ConflictEntry.Kind.DISH, id, it)
                    }
                }
                menusToAlignBase.forEach { id ->
                    syncStore.readRecord(ConflictEntry.Kind.MENU, id)?.let {
                        syncStore.writeBase(ConflictEntry.Kind.MENU, id, it)
                    }
                }
            }
        }

        // 4. 先同步图片：这样菜谱落盘后 UI 渲染封面图时文件已经在磁盘上
        for (rel in imagesToPull) {
            val bytes = api.downloadImage(peer, rel, identity, group.secret, myPort)
            if (bytes != null && bytes.isNotEmpty()) {
                syncStore.writeImage(rel, bytes)
            }
        }
        for (rel in imagesToPush) {
            val bytes = syncStore.readImage(rel) ?: continue
            api.uploadImage(peer, rel, bytes, identity, group.secret, myPort)
        }

        var pulled = 0
        var pushed = 0
        val conflicts = mutableListOf<ConflictEntry>()
        val pushDishes = LinkedHashMap<String, String>()
        val pushMenus = LinkedHashMap<String, String>()

        // 5. 拉取对端新/改记录并在本地做三方合并
        if (dishesToFetch.isNotEmpty() || menusToFetch.isNotEmpty()) {
            val fetched = api.fetchRecords(
                peer = peer,
                req = FetchRecordsRequest(dishes = dishesToFetch, menus = menusToFetch),
                identity = identity,
                secret = group.secret,
                myPort = myPort,
            )
            SyncLock.mutex.withLock {
                fetched.dishes.forEach { (id, raw) ->
                    val res = syncStore.applyIncoming(ConflictEntry.Kind.DISH, id, raw)
                    if (res.changed) pulled++
                    res.mergedBackJson?.let { pushDishes[id] = it }
                    res.conflict?.let { conflicts += it }
                }
                fetched.menus.forEach { (id, raw) ->
                    val res = syncStore.applyIncoming(ConflictEntry.Kind.MENU, id, raw)
                    if (res.changed) pulled++
                    res.mergedBackJson?.let { pushMenus[id] = it }
                    res.conflict?.let { conflicts += it }
                }
            }
        }

        // 6. 读取需要推给对端的本地记录
        if (dishesToPush.isNotEmpty() || menusToPush.isNotEmpty()) {
            SyncLock.mutex.withLock {
                dishesToPush.forEach { id ->
                    if (id !in pushDishes) {
                        syncStore.readRecord(ConflictEntry.Kind.DISH, id)?.let { pushDishes[id] = it }
                    }
                }
                menusToPush.forEach { id ->
                    if (id !in pushMenus) {
                        syncStore.readRecord(ConflictEntry.Kind.MENU, id)?.let { pushMenus[id] = it }
                    }
                }
            }
        }

        // 7. 推送并处理对端合并回传
        if (pushDishes.isNotEmpty() || pushMenus.isNotEmpty()) {
            val resp = api.pushRecords(
                peer = peer,
                payload = RecordsPayload(dishes = pushDishes, menus = pushMenus),
                identity = identity,
                secret = group.secret,
                myPort = myPort,
            )
            pushed += resp.applied
            SyncLock.mutex.withLock {
                pushDishes.forEach { (id, raw) ->
                    if (id !in resp.merged.dishes) {
                        syncStore.writeBase(ConflictEntry.Kind.DISH, id, raw)
                    }
                }
                pushMenus.forEach { (id, raw) ->
                    if (id !in resp.merged.menus) {
                        syncStore.writeBase(ConflictEntry.Kind.MENU, id, raw)
                    }
                }
                resp.merged.dishes.forEach { (id, raw) ->
                    val res = syncStore.applyIncoming(ConflictEntry.Kind.DISH, id, raw)
                    if (res.changed) pulled++
                    res.conflict?.let { conflicts += it }
                }
                resp.merged.menus.forEach { (id, raw) ->
                    val res = syncStore.applyIncoming(ConflictEntry.Kind.MENU, id, raw)
                    if (res.changed) pulled++
                    res.conflict?.let { conflicts += it }
                }
            }
        }

        peers.markSynced(peer.nodeId, true)

        // 8. 刷新名册（过滤 selfNodeId）
        runCatching {
            val refreshed = api.peers(peer, identity, group.secret, myPort)
            if (refreshed.isNotEmpty()) peers.mergeRemote(refreshed, selfNodeId)
        }

        DiagLog.i(
            TAG,
            "[$peerLabel] 同步完成 pull=$pulled push=$pushed imgPull=${imagesToPull.size} " +
                "imgPush=${imagesToPush.size} conflicts=${conflicts.size}",
        )
        return Outcome(pulled = pulled, pushed = pushed, report = ConflictReport(entries = conflicts))
    }

    private fun classifyRecords(
        local: Map<String, RecordMeta>,
        remote: Map<String, RecordMeta>,
        bases: Map<String, String?>,
        toFetch: MutableList<String>,
        toPush: MutableList<String>,
        toAlignBase: MutableList<String>,
    ) {
        val allIds = (local.keys + remote.keys).sorted()
        for (id in allIds) {
            val l = local[id]
            val r = remote[id]
            val b = bases[id]
            when {
                l == null && r != null -> toFetch += id
                l != null && r == null -> toPush += id
                l != null && r != null -> {
                    if (l.hash == r.hash) {
                        if (b != l.hash) toAlignBase += id
                    } else if (b != null && l.hash == b) {
                        toFetch += id
                    } else if (b != null && r.hash == b) {
                        toPush += id
                    } else {
                        // 并发修改或缺少基线 → 先拉取并做三方合并，再把合并结果推回
                        toFetch += id
                    }
                }
            }
        }
    }

    private suspend fun rediscoverAndUpdatePeers(group: MeshGroup, selfNodeId: String): List<Peer> {
        val discovery = lanDiscovery ?: return emptyList()
        val now = System.currentTimeMillis()
        if (now - lastRediscoverAt < REDISCOVER_COOLDOWN_MS) return emptyList()
        lastRediscoverAt = now

        val myTag = MeshCrypto.groupTag(group.secret)
        DiagLog.i(TAG, "开始自动重扫局域网以发现漂移 IP (groupTag=$myTag)")
        val scanned = runCatching { discovery.scan(selfNodeId) }.getOrDefault(emptyList())
        val updated = mutableListOf<Peer>()
        for (node in scanned) {
            if (node.nodeId.isBlank() || node.nodeId == selfNodeId) continue
            val existing = peers.find(node.nodeId)
            val sameFamily = node.groupTag == myTag || existing != null
            if (!sameFamily) continue

            if (existing != null) {
                if (existing.address != node.address && node.address.isNotBlank()) {
                    DiagLog.i(TAG, "重扫刷新对端地址 ${existing.name}: ${existing.address} -> ${node.address}")
                    peers.updateAddress(node.nodeId, node.address)
                    peers.find(node.nodeId)?.let { updated += it }
                }
            } else if (node.address.isNotBlank()) {
                val added = Peer(
                    nodeId = node.nodeId,
                    name = node.name,
                    address = node.address,
                    lastSeenAt = now,
                    synced = false,
                )
                peers.upsert(added)
                updated += added
                DiagLog.i(TAG, "重扫发现同组新对端 ${node.name}@${node.address}")
            }
        }
        return updated
    }

    private companion object {
        const val TAG = "MeshSync"
        const val REDISCOVER_COOLDOWN_MS = 30_000L
    }
}

/** 对端地址解析：`host:port` → 可用的 base URL */
internal fun peerBaseUrl(address: String, defaultPort: Int): String {
    val host = address.substringBefore(":")
    val port = address.substringAfter(":", defaultPort.toString()).toIntOrNull() ?: defaultPort
    return "http://$host:$port"
}
