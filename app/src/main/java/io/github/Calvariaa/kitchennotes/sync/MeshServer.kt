package io.github.Calvariaa.kitchennotes.sync

import android.content.Context
import android.util.Log
import io.github.Calvariaa.kitchennotes.data.MeshGroup
import io.github.Calvariaa.kitchennotes.data.SettingsStore
import io.github.Calvariaa.kitchennotes.data.UserIdentity
import io.github.Calvariaa.kitchennotes.diag.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLDecoder

/**
 * Route B 对等节点 HTTP 服务端。
 *
 * 暴露端点：
 *  - `GET  /mesh/hello`          公开局域网探针（返回 nodeId / 组名 / groupTag / port）
 *  - `POST /mesh/join`           凭加入码交换密封家庭密钥（无需 Kn2 签名）
 *  - `GET  /mesh/info`           节点信息 + 已知成员名册（需 Kn2 鉴权）
 *  - `GET  /sync/manifest`       本地记录清单与哈希（需 Kn2 鉴权）
 *  - `POST /sync/records/fetch`  按 id 批量拉取菜谱/菜单 JSON（需 Kn2 鉴权）
 *  - `POST /sync/records/push`   接收对端记录并做字段级三方合并（需 Kn2 鉴权）
 *  - `GET  /sync/image?path=...` 下载图片字节（需 Kn2 鉴权）
 *  - `POST /sync/image?path=...` 上传图片字节（需 Kn2 鉴权）
 */
class MeshServer(
    private val syncStore: SyncStore,
    private val peers: PeerRegistry,
    private val portProvider: () -> Int,
    private val deviceNameProvider: () -> String,
    private val appVersionProvider: () -> String,
    private val allowLoopback: Boolean = false,
) {
    constructor(
        ctx: Context,
        settings: SettingsStore,
        syncStore: SyncStore,
        peers: PeerRegistry,
    ) : this(
        syncStore = syncStore,
        peers = peers,
        portProvider = { settings.get().serverPort },
        deviceNameProvider = {
            runCatching { android.os.Build.MODEL.takeIf { it.isNotBlank() } }.getOrDefault("Android")
                ?: "Android"
        },
        appVersionProvider = {
            runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
            }.getOrDefault("")
        },
        allowLoopback = false,
    )

    private var server: MiniHttpServer? = null

    @Volatile
    var running: Boolean = false
        private set

    val listeningPort: Int
        get() = server?.actualPort ?: 0

    @Volatile
    var lastError: SyncError? = null
        private set

    /** 对端推入新记录/触发合并后回调（刷新 UI + 展示同字段冲突弹窗） */
    @Volatile
    var onPeerChange: ((ConflictReport) -> Unit)? = null

    /** 新成员加入或未知同组对端首次认证连入时回调（刷新成员列表） */
    @Volatile
    var onPeersUpdated: (() -> Unit)? = null

    @Volatile
    private var identity: UserIdentity? = null

    @Volatile
    private var group: MeshGroup? = null

    @Volatile
    private var groupNameOverride: String? = null

    private val seenNonces = LinkedHashMap<String, Long>(256, 0.75f, true)

    fun deviceName(): String = deviceNameProvider()

    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !isIgnoredInterface(it.name) }
            .flatMap { nif ->
                nif.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }
                    .mapNotNull { addr -> addr.hostAddress?.let { Triple(nif.name.orEmpty(), addr, it) } }
            }
            .sortedWith(
                compareByDescending<Triple<String, Inet4Address, String>> { isPreferredLanName(it.first) }
                    .thenByDescending { it.second.isSiteLocalAddress },
            )
            .map { it.third }
            .distinct()
    }.getOrDefault(emptyList())

    fun setGroupName(name: String) {
        groupNameOverride = name.trim().takeIf { it.isNotBlank() }
    }

    fun updateGroup(group: MeshGroup?) {
        this.group = group
        groupNameOverride = group?.name?.trim()?.takeIf { it.isNotBlank() }
    }

    fun updateIdentity(identity: UserIdentity) {
        this.identity = identity
    }

    private fun claimNonce(nonce: String, now: Long): Boolean = synchronized(seenNonces) {
        val cutoff = now - MeshCrypto.MAX_SKEW_MS
        val it = seenNonces.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value < cutoff || seenNonces.size > MAX_NONCES) it.remove() else break
        }
        if (seenNonces.containsKey(nonce)) return false
        seenNonces[nonce] = now
        true
    }

    suspend fun start(identity: UserIdentity, group: MeshGroup) = withContext(Dispatchers.IO) {
        this@MeshServer.identity = identity
        this@MeshServer.group = group
        this@MeshServer.groupNameOverride = group.name.trim().takeIf { it.isNotBlank() }
        if (running) return@withContext

        val port = portProvider()
        try {
            val http = MiniHttpServer(port)
            val guard = MeshGuard(
                peers = peers,
                groupProvider = { this@MeshServer.group },
                claimNonce = ::claimNonce,
                allowLoopback = allowLoopback,
            )

            http.route("/mesh/hello") { call ->
                val g = this@MeshServer.group
                val tag = g?.takeIf { it.isConfigured }?.let { MeshCrypto.groupTag(it.secret) }.orEmpty()
                val actual = http.actualPort
                val body = buildString {
                    append("""{"app":"kitchen-notes","version":3""")
                    append(""","nodeId":""").append(jsonStr(MeshCrypto.nodeId(this@MeshServer.identity?.sshPublicKey.orEmpty())))
                    append(""","name":""").append(jsonStr(deviceName()))
                    append(""","groupName":""").append(jsonStr(groupNameOverride ?: g?.name ?: ""))
                    append(""","hasGroup":""").append(g?.isConfigured == true)
                    append(""","groupTag":""").append(jsonStr(tag))
                    append(""","port":""").append(actual)
                    append("}")
                }
                runCatching { call.respondJson(200, body) }
            }

            http.route("/mesh/join") { call ->
                try {
                    handleJoin(call, guard, http.actualPort)
                } catch (t: Throwable) {
                    Log.w(TAG, "join failed", t)
                    runCatching { call.respondJson(500, """{"error":"internal"}""") }
                }
            }

            http.route("/mesh/info") { call ->
                val auth = guard.authorize(call)
                if (auth == null) {
                    runCatching { call.respondText(403, "forbidden") }
                    return@route
                }
                if (auth.newlyRegistered) onPeersUpdated?.invoke()
                val me = this@MeshServer.identity
                val g = this@MeshServer.group
                if (me == null || g == null) {
                    runCatching { call.respondText(503, "not ready") }
                    return@route
                }
                val recipeCount = syncStore.dishesDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.size ?: 0
                val body = MeshWire.infoBody(
                    identity = me,
                    nodeId = MeshCrypto.nodeId(me.sshPublicKey),
                    group = g,
                    port = http.actualPort,
                    peers = peers.all(),
                    recipeCount = recipeCount,
                    appVersion = appVersionProvider(),
                )
                runCatching { call.respondJson(200, body) }
            }

            http.route("/sync/manifest") { call ->
                if (call.method != "GET") {
                    runCatching { call.respondText(400, "GET required") }
                    return@route
                }
                val auth = guard.authorize(call)
                if (auth == null) {
                    runCatching { call.respondText(403, "forbidden") }
                    return@route
                }
                if (auth.newlyRegistered) onPeersUpdated?.invoke()
                val me = this@MeshServer.identity
                val selfId = me?.let { MeshCrypto.nodeId(it.sshPublicKey) }.orEmpty()
                val manifest = runBlocking {
                    SyncLock.mutex.withLock {
                        syncStore.buildManifest(selfId, me?.name ?: deviceName(), http.actualPort)
                    }
                }
                runCatching { call.respondJson(200, MeshWire.encodeManifest(manifest)) }
            }

            http.route("/sync/records/fetch") { call ->
                if (call.method != "POST") {
                    runCatching { call.respondText(400, "POST required") }
                    return@route
                }
                val auth = guard.authorize(call)
                if (auth == null) {
                    runCatching { call.respondText(403, "forbidden") }
                    return@route
                }
                if (auth.newlyRegistered) onPeersUpdated?.invoke()
                val req = MeshWire.decodeFetchRequest(call.bodyText())
                if (req == null) {
                    runCatching { call.respondText(400, "bad fetch request") }
                    return@route
                }
                val payload = runBlocking {
                    SyncLock.mutex.withLock {
                        val dishes = LinkedHashMap<String, String>()
                        req.dishes.forEach { id ->
                            syncStore.readRecord(ConflictEntry.Kind.DISH, id)?.let { dishes[id] = it }
                        }
                        val menus = LinkedHashMap<String, String>()
                        req.menus.forEach { id ->
                            syncStore.readRecord(ConflictEntry.Kind.MENU, id)?.let { menus[id] = it }
                        }
                        RecordsPayload(dishes = dishes, menus = menus)
                    }
                }
                runCatching { call.respondJson(200, MeshWire.encodeRecordsPayload(payload)) }
            }

            http.route("/sync/records/push") { call ->
                if (call.method != "POST") {
                    runCatching { call.respondText(400, "POST required") }
                    return@route
                }
                val auth = guard.authorize(call)
                if (auth == null) {
                    runCatching { call.respondText(403, "forbidden") }
                    return@route
                }
                if (auth.newlyRegistered) onPeersUpdated?.invoke()
                val payload = MeshWire.decodeRecordsPayload(call.bodyText())
                if (payload == null) {
                    runCatching { call.respondText(400, "bad records payload") }
                    return@route
                }

                var applied = 0
                val mergedDishes = LinkedHashMap<String, String>()
                val mergedMenus = LinkedHashMap<String, String>()
                val conflicts = mutableListOf<ConflictEntry>()

                runBlocking {
                    SyncLock.mutex.withLock {
                        payload.dishes.forEach { (id, raw) ->
                            val res = syncStore.applyIncoming(ConflictEntry.Kind.DISH, id, raw)
                            if (res.changed) applied++
                            res.mergedBackJson?.let { mergedDishes[id] = it }
                            res.conflict?.let { conflicts += it }
                        }
                        payload.menus.forEach { (id, raw) ->
                            val res = syncStore.applyIncoming(ConflictEntry.Kind.MENU, id, raw)
                            if (res.changed) applied++
                            res.mergedBackJson?.let { mergedMenus[id] = it }
                            res.conflict?.let { conflicts += it }
                        }
                    }
                }

                val resp = PushRecordsResponse(
                    applied = applied,
                    merged = RecordsPayload(dishes = mergedDishes, menus = mergedMenus),
                )
                runCatching { call.respondJson(200, MeshWire.encodePushResponse(resp)) }

                val report = ConflictReport(entries = conflicts)
                if (applied > 0 || report.needsAttention) {
                    DiagLog.i(
                        TAG,
                        "收到 ${auth.name.ifBlank { auth.nodeId.take(12) }} push: " +
                            "applied=$applied mergedBack=${mergedDishes.size + mergedMenus.size} " +
                            "conflicts=${report.lostCount}",
                    )
                    onPeerChange?.invoke(report)
                }
            }

            http.route("/sync/image") { call ->
                val auth = guard.authorize(call)
                if (auth == null) {
                    runCatching { call.respondText(403, "forbidden") }
                    return@route
                }
                if (auth.newlyRegistered) onPeersUpdated?.invoke()
                val rawPath = call.query?.split('&')
                    ?.firstOrNull { it.startsWith("path=") }
                    ?.substringAfter('=')
                    .orEmpty()
                val relPath = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault("")
                if (!syncStore.isValidImagePath(relPath)) {
                    runCatching { call.respondText(400, "invalid image path") }
                    return@route
                }
                when (call.method) {
                    "GET" -> {
                        val bytes = syncStore.readImage(relPath)
                        if (bytes == null) {
                            runCatching { call.respondText(404, "not found") }
                        } else {
                            runCatching { call.respond(200, "application/octet-stream", bytes) }
                        }
                    }
                    "POST" -> {
                        if (call.body.isEmpty()) {
                            runCatching { call.respondText(400, "empty image body") }
                            return@route
                        }
                        val stored = syncStore.writeImage(relPath, call.body)
                        runCatching { call.respondJson(200, """{"stored":$stored}""") }
                    }
                    else -> runCatching { call.respondText(400, "unsupported method") }
                }
            }

            http.start()
            server = http
            running = true
            lastError = null
            val bound = http.actualPort
            Log.i(TAG, "mesh node listening on $bound")
            DiagLog.i(
                TAG,
                "节点服务已启动 port=$bound 地址=${addresses().joinToString(",").ifBlank { "<无网卡地址>" }} " +
                    "group=${group.name}",
            )
        } catch (t: Throwable) {
            Log.w(TAG, "start failed", t)
            DiagLog.e(TAG, "节点服务启动失败 port=$port hint=${bindHint(t)}", t)
            lastError = if (t is java.net.BindException) {
                SyncError(SyncError.Kind.PORT_UNAVAILABLE, "$port", bindHint(t))
            } else {
                SyncError(
                    SyncError.Kind.PORT_UNAVAILABLE,
                    "$port",
                    "${t.javaClass.simpleName}: ${t.message ?: bindHint(t)}",
                )
            }
            runCatching { server?.stop() }
            server = null
            running = false
        }
    }

    suspend fun restart(identity: UserIdentity, group: MeshGroup) {
        stop()
        start(identity, group)
    }

    private fun bindHint(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            msg.contains("EADDRINUSE", ignoreCase = true) ->
                "EADDRINUSE — another app (or a previous instance of this one) is already on this port"
            msg.contains("EACCES", ignoreCase = true) ->
                "EACCES — the system refused this port; pick a different one"
            msg.isNotBlank() -> msg
            else -> t.javaClass.simpleName
        }
    }

    private fun handleJoin(call: HttpCall, guard: MeshGuard, actualPort: Int) {
        val req = MeshWire.decodeJoinRequest(call.bodyText())
        val g = group
        if (req == null || req.publicKey.isBlank() || req.nodeId.isBlank()) {
            call.respondJson(400, """{"error":"missingFields"}""")
            return
        }
        if (g == null || !g.isConfigured) {
            call.respondJson(409, """{"error":"noGroup"}""")
            return
        }
        if (MeshCrypto.nodeId(req.publicKey) != req.nodeId) {
            call.respondJson(400, """{"error":"badIdentity"}""")
            return
        }
        if (!MeshCrypto.inviteMatches(g.secret, req.inviteCode)) {
            call.respondJson(403, """{"error":"token"}""")
            return
        }

        val sealed = MeshCrypto.encryptForPeer(req.publicKey, g.secret)
        if (sealed == null) {
            call.respondJson(400, """{"error":"badPublicKey"}""")
            return
        }

        guard.addPeer(req, call.remote, actualPort)
        onPeersUpdated?.invoke()
        val me = identity
        if (me == null) {
            call.respondJson(503, """{"error":"not ready"}""")
            return
        }
        call.respondJson(
            200,
            MeshWire.joinResponseBody(
                groupName = g.name,
                sealedSecret = sealed,
                self = me,
                selfNodeId = MeshCrypto.nodeId(me.sshPublicKey),
                port = actualPort,
                peers = peers.all(),
            ),
        )
        Log.i(TAG, "peer joined: ${req.nodeId} (${req.name})")
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        if (running || server != null) {
            DiagLog.i(TAG, "节点服务停止")
        }
        runCatching { server?.stop() }
        server = null
        running = false
    }

    fun addresses(): List<String> {
        val port = listeningPort.takeIf { it > 0 } ?: portProvider()
        return localAddresses().map { "$it:$port" }
    }

    private fun isPreferredLanName(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("wlan") || n.startsWith("eth") || n.startsWith("ap") || n.startsWith("swlan")
    }

    private fun isIgnoredInterface(name: String?): Boolean {
        val n = name?.lowercase() ?: return false
        return IGNORED_IFACE_PREFIXES.any { n.startsWith(it) }
    }

    private companion object {
        const val TAG = "MeshServer"
        const val MAX_NONCES = 2048
        val IGNORED_IFACE_PREFIXES = listOf(
            "rmnet", "ccmni", "tun", "tap", "ppp", "pdp", "dummy", "lo", "v4-", "r_rmnet", "clat",
        )

        fun jsonStr(s: String): String = buildString {
            append('"')
            s.forEach { c ->
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
                }
            }
            append('"')
        }
    }
}
