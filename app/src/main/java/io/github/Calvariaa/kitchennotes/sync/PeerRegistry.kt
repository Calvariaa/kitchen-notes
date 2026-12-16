package io.github.Calvariaa.kitchennotes.sync

import android.util.Log
import io.github.Calvariaa.kitchennotes.data.MeshGroup
import io.github.Calvariaa.kitchennotes.data.Peer
import io.github.Calvariaa.kitchennotes.data.SettingsStore
import io.github.Calvariaa.kitchennotes.diag.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLDecoder

/**
 * 已知节点名册。
 *
 * 严格以 `nodeId`（SSH 公钥指纹）为主键，不用 `email` 去重 ——
 * 同一个人两台手机填同一邮箱时绝不会互相顶掉。
 */
class PeerRegistry(
    private val loadFn: () -> List<Peer>,
    private val saveFn: (List<Peer>) -> Unit,
    private val allowLoopback: Boolean = false,
) {
    constructor(settings: SettingsStore) : this(
        loadFn = { settings.peers() },
        saveFn = { settings.savePeersBlocking(it) },
        allowLoopback = false,
    )

    private val lock = Any()
    private var cache: List<Peer>? = null

    private fun loadLocked(): List<Peer> {
        cache?.let { return it }
        val loaded = runCatching { loadFn() }.getOrDefault(emptyList())
        cache = loaded
        return loaded
    }

    private fun commitLocked(next: List<Peer>) {
        cache = next
        runCatching { saveFn(next) }
            .onFailure { Log.w("PeerRegistry", "save peers failed", it) }
    }

    fun all(): List<Peer> = synchronized(lock) {
        loadLocked().filter { it.nodeId.isNotBlank() }
    }

    fun find(nodeId: String): Peer? = synchronized(lock) {
        loadLocked().firstOrNull { it.nodeId == nodeId }
    }

    suspend fun upsert(peer: Peer) = withContext(Dispatchers.IO) {
        upsertBlocking(peer)
    }

    fun upsertBlocking(peer: Peer) {
        if (peer.nodeId.isBlank()) return
        synchronized(lock) {
            val current = loadLocked()
            val next = current.filterNot { it.nodeId == peer.nodeId } + peer
            commitLocked(next)
        }
    }

    private fun isLoopback(addr: String): Boolean {
        val host = addr.substringBefore(':')
        return host.startsWith("127.") || host == "::1" || host.equals("localhost", ignoreCase = true)
    }

    /**
     * 更新已有节点的当前已知地址（用于收到对端请求时的被动地址刷新）。
     */
    fun touch(nodeId: String, address: String) {
        if (nodeId.isBlank() || address.isBlank()) return
        if (!allowLoopback && isLoopback(address)) return
        synchronized(lock) {
            val current = loadLocked()
            val existing = current.firstOrNull { it.nodeId == nodeId } ?: return
            val now = System.currentTimeMillis()
            if (existing.address == address && now - existing.lastSeenAt < 60_000L) return
            commitLocked(
                current.map {
                    if (it.nodeId == nodeId) it.copy(address = address, lastSeenAt = now) else it
                },
            )
        }
    }

    /**
     * 局域网重新扫描发现对端新 IP 后强制刷新地址。
     */
    fun updateAddress(nodeId: String, address: String) {
        if (nodeId.isBlank() || address.isBlank()) return
        if (!allowLoopback && isLoopback(address)) return
        synchronized(lock) {
            val current = loadLocked()
            val existing = current.firstOrNull { it.nodeId == nodeId } ?: return
            val now = System.currentTimeMillis()
            if (existing.address == address && now - existing.lastSeenAt < 5_000L) return
            commitLocked(
                current.map {
                    if (it.nodeId == nodeId) it.copy(address = address, lastSeenAt = now) else it
                },
            )
        }
    }

    /**
     * 当 `Kn2` 鉴权通过时调用：即使该节点此前未与本机直连过（例如 3 台设备中 B 和 C），
     * 只要它持有同一家庭密钥 `secret`，就会被自动登记/刷新进本机名册。
     *
     * 端口优先使用对端通过 `X-Kn-Port` 自报的监听端口；否则保留名册里已记录的对端端口，
     * 绝不用本机端口覆盖对端自定义端口。
     */
    fun touchOrAdd(
        nodeId: String,
        name: String,
        remoteIp: String,
        advertisedPort: Int?,
        fallbackPort: Int,
    ): Boolean {
        if (nodeId.isBlank()) return false
        val loopback = isLoopback(remoteIp)
        val usableIp = remoteIp.isNotBlank() && remoteIp != "0.0.0.0" && (allowLoopback || !loopback)
        synchronized(lock) {
            val current = loadLocked()
            val existing = current.firstOrNull { it.nodeId == nodeId }
            val now = System.currentTimeMillis()
            val existingPort = existing?.address
                ?.substringAfter(':', "")
                ?.toIntOrNull()
                ?.takeIf { it in 1..65535 }
            val port = advertisedPort?.takeIf { it in 1..65535 }
                ?: existingPort
                ?: fallbackPort.takeIf { it in 1..65535 }
            val newAddr = if (usableIp && port != null) "$remoteIp:$port" else existing?.address.orEmpty()

            if (existing == null) {
                val created = Peer(
                    nodeId = nodeId,
                    name = name,
                    address = newAddr,
                    lastSeenAt = now,
                    synced = false,
                )
                commitLocked(current + created)
                return true
            }

            val nextName = existing.name.ifBlank { name }
            val sameAddr = existing.address == newAddr
            if (sameAddr && existing.name == nextName && now - existing.lastSeenAt < 60_000L) {
                return false
            }
            commitLocked(
                current.map {
                    if (it.nodeId == nodeId) {
                        it.copy(
                            name = nextName,
                            address = newAddr.ifBlank { it.address },
                            lastSeenAt = now,
                        )
                    } else {
                        it
                    }
                },
            )
            return false
        }
    }

    /** 合并一批从对端名册拿到的节点，显式过滤掉本机自身 `selfNodeId` */
    suspend fun mergeRemote(incoming: List<Peer>, selfNodeId: String = "") = withContext(Dispatchers.IO) {
        if (incoming.isEmpty()) return@withContext
        synchronized(lock) {
            val current = loadLocked().toMutableList()
            var changed = false
            incoming.forEach { remote ->
                if (remote.nodeId.isBlank()) return@forEach
                if (selfNodeId.isNotBlank() && remote.nodeId == selfNodeId) return@forEach
                val idx = current.indexOfFirst { it.nodeId == remote.nodeId }
                if (idx < 0) {
                    current += remote.copy(synced = false)
                    changed = true
                } else {
                    val local = current[idx]
                    val nextAddr = when {
                        remote.address.isBlank() -> local.address
                        !allowLoopback && isLoopback(remote.address) -> local.address
                        local.address.isBlank() -> remote.address
                        remote.lastSeenAt > local.lastSeenAt -> remote.address
                        else -> local.address
                    }
                    val merged = local.copy(
                        name = local.name.ifBlank { remote.name },
                        email = local.email.ifBlank { remote.email },
                        address = nextAddr,
                        publicKey = local.publicKey.ifBlank { remote.publicKey },
                    )
                    if (merged != local) {
                        current[idx] = merged
                        changed = true
                    }
                }
            }
            if (changed) commitLocked(current)
        }
    }

    suspend fun remove(nodeId: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            commitLocked(loadLocked().filterNot { it.nodeId == nodeId })
        }
    }

    suspend fun markSynced(nodeId: String, synced: Boolean) = withContext(Dispatchers.IO) {
        markSyncedBlocking(nodeId, synced)
    }

    fun markSyncedBlocking(nodeId: String, synced: Boolean) {
        synchronized(lock) {
            val current = loadLocked()
            if (current.none { it.nodeId == nodeId && it.synced != synced }) return
            commitLocked(current.map { if (it.nodeId == nodeId) it.copy(synced = synced) else it })
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) { clearBlocking() }

    fun clearBlocking() = synchronized(lock) { commitLocked(emptyList()) }
}

/**
 * 请求鉴权（`Kn2` 基于家庭共享密钥 `secret` 的 HMAC-SHA256）：
 *  1. 时间戳在 10 分钟窗口内；
 *  2. `HMAC-SHA256(secret, "KN2\nMETHOD\nPATH\nNODEID\nTIMEMS\nNONCE")` 校验通过；
 *  3. nonce 未在窗口内重放。
 *
 * 只要持有同一份家庭密钥 `secret`，三台以上设备中此前未直连过的成员也能直接互通，不再被旧白名单误拒为 403。
 */
internal class MeshGuard(
    private val peers: PeerRegistry,
    private val groupProvider: () -> MeshGroup?,
    /** @return false 表示这个 nonce 已经用过（重放） */
    private val claimNonce: (String, Long) -> Boolean,
    private val allowLoopback: Boolean = false,
) {
    data class AuthPeer(
        val nodeId: String,
        val name: String,
        val remote: String,
        val port: Int?,
        val newlyRegistered: Boolean,
    )

    fun authorize(call: HttpCall): AuthPeer? {
        val header = call.header("Authorization") ?: run {
            DiagLog.w(TAG, "拒绝 ${call.method} ${call.path} from ${call.remote}: 没有 Authorization 头")
            return null
        }
        val parts = header.trim().split(' ')
        if (parts.size != 5 || parts[0] != "Kn2") {
            DiagLog.w(TAG, "拒绝 ${call.method} ${call.path} from ${call.remote}: 头格式不是 Kn2")
            return null
        }
        val nodeId = parts[1]
        val timeMs = parts[2].toLongOrNull() ?: run {
            DiagLog.w(TAG, "拒绝 ${call.method} ${call.path} from ${call.remote}: 时间戳不是数字")
            return null
        }
        val nonce = parts[3]
        val macHex = parts[4]

        val group = groupProvider()
        if (group == null || !group.isConfigured) {
            DiagLog.w(TAG, "拒绝 ${call.method} ${call.path} from ${call.remote}: 本机尚未加入家庭组")
            return null
        }

        val now = System.currentTimeMillis()
        if (kotlin.math.abs(now - timeMs) > MeshCrypto.MAX_SKEW_MS) {
            DiagLog.w(
                TAG,
                "拒绝 ${call.method} ${call.path}: 时钟偏差 ${(now - timeMs) / 1000}s 超过 ${MeshCrypto.MAX_SKEW_MS / 1000}s " +
                    "（node=${nodeId.take(24)}）",
            )
            return null
        }

        if (!MeshCrypto.verifyV2(group.secret, call.method, call.path, nodeId, timeMs, nonce, macHex)) {
            DiagLog.w(
                TAG,
                "拒绝 ${call.method} ${call.path} from ${call.remote}: Kn2 密钥校验失败 (node=${nodeId.take(24)})",
            )
            return null
        }

        if (!claimNonce(nonce, now)) {
            DiagLog.w(TAG, "拒绝 ${call.method} ${call.path}: nonce 重放")
            return null
        }

        val advertisedPort = call.header(MeshAuth.HEADER_PORT)?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }
        val rawName = call.header(MeshAuth.HEADER_NAME).orEmpty()
        val peerName = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
        val newlyRegistered = peers.touchOrAdd(
            nodeId = nodeId,
            name = peerName,
            remoteIp = call.remote,
            advertisedPort = advertisedPort,
            fallbackPort = call.localPort,
        )
        return AuthPeer(
            nodeId = nodeId,
            name = peerName,
            remote = call.remote,
            port = advertisedPort,
            newlyRegistered = newlyRegistered,
        )
    }

    fun addPeer(req: JoinRequest, remote: String, fallbackPort: Int) {
        val isLoop = remote.startsWith("127.") || remote == "::1"
        val usableRemote = remote.isNotBlank() && remote != "0.0.0.0" && (allowLoopback || !isLoop)
        val peerPort = req.port.takeIf { it in 1..65535 } ?: fallbackPort
        DiagLog.i(
            TAG,
            "新增名册项 node=${req.nodeId.take(24)} name=${req.name} remote=$remote port=$peerPort" +
                (if (usableRemote) "" else "（回环来源，地址留空）"),
        )
        peers.upsertBlocking(
            Peer(
                nodeId = req.nodeId,
                name = req.name.ifBlank { req.email },
                email = req.email,
                publicKey = req.publicKey,
                address = if (usableRemote) "$remote:$peerPort" else "",
                lastSeenAt = System.currentTimeMillis(),
            ),
        )
    }

    companion object {
        private const val TAG = "MeshGuard"
    }
}
