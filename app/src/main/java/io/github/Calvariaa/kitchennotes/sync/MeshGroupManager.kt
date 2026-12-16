package io.github.Calvariaa.kitchennotes.sync

import android.content.Context
import android.util.Log
import io.github.Calvariaa.kitchennotes.data.MeshGroup
import io.github.Calvariaa.kitchennotes.data.Peer
import io.github.Calvariaa.kitchennotes.data.SettingsStore
import io.github.Calvariaa.kitchennotes.data.UserIdentity
import io.github.Calvariaa.kitchennotes.diag.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 家庭组的创建、加入、改名、重启与离开 —— 用户动作的编排层。
 */
class MeshGroupManager(
    private val settings: SettingsStore,
    private val peers: PeerRegistry,
    private val server: MeshServer,
    private val meshSync: MeshSync,
) {
    constructor(
        ctx: Context,
        settings: SettingsStore,
        peers: PeerRegistry,
        server: MeshServer,
        meshSync: MeshSync,
    ) : this(settings, peers, server, meshSync)

    /** 创建家庭：本机生成 secret，从此这台设备就是「第一个节点」 */
    suspend fun create(identity: UserIdentity, name: String): MeshGroup =
        withContext(Dispatchers.IO) {
            val group = MeshGroup(
                name = name.trim().ifBlank { "Kitchen" },
                secret = MeshCrypto.newSecret(),
                joinedAt = System.currentTimeMillis(),
            )
            settings.saveGroup(group)
            peers.clear()
            server.start(identity, group)
            server.updateGroup(group)
            group
        }

    /** 加入家庭：扫到对端 → 用加入码换 secret → 拉名册 → 立即双向对齐数据 */
    suspend fun join(
        identity: UserIdentity,
        target: DiscoveredNode,
        inviteCode: String,
    ): JoinOutcomeFull = withContext(Dispatchers.IO) {
        val port = settings.get().serverPort
        val outcome = MeshApi(settings).join(target, inviteCode, identity, port)

        settings.saveGroup(outcome.group)

        val selfId = MeshCrypto.nodeId(identity.sshPublicKey)
        peers.mergeRemote(outcome.peers, selfId)

        server.start(identity, outcome.group)
        server.updateGroup(outcome.group)

        val result = runCatching {
            meshSync.syncAll(identity, outcome.group, selfId, silent = false)
        }.onFailure {
            DiagLog.w("MeshGroupManager", "加入后首次同步未立即完成", it)
        }.getOrNull()

        JoinOutcomeFull(outcome.group, peers.all(), result ?: SyncResult())
    }

    /** 重启节点 HTTP 服务（保留家庭密钥与名册） */
    suspend fun restartServer(identity: UserIdentity): Boolean = withContext(Dispatchers.IO) {
        val g = settings.group() ?: return@withContext false
        server.restart(identity, g)
        server.running
    }

    /** 改名。secret 不变，所以加入码不变，其他节点不用重新加入 */
    suspend fun rename(name: String): MeshGroup? = withContext(Dispatchers.IO) {
        val current = settings.group() ?: return@withContext null
        val updated = current.copy(name = name.trim().ifBlank { current.name })
        settings.saveGroup(updated)
        server.updateGroup(updated)
        updated
    }

    /** 离开家庭。保留本地菜谱和菜单，仅停止监听并清掉家庭密钥与名册 */
    suspend fun leave() = withContext(Dispatchers.IO) {
        runCatching { server.stop() }
        settings.saveGroup(MeshGroup(name = "", secret = ""))
        settings.clearGroup()
        peers.clear()
        Log.i("MeshGroupManager", "left group, local data kept")
    }

    class JoinOutcomeFull(
        val group: MeshGroup,
        val peers: List<Peer>,
        val sync: SyncResult,
    )
}
