package io.github.Calvariaa.kitchennotes.sync

import android.util.Log
import io.github.Calvariaa.kitchennotes.data.MeshGroup
import io.github.Calvariaa.kitchennotes.data.Peer
import io.github.Calvariaa.kitchennotes.data.SettingsStore
import io.github.Calvariaa.kitchennotes.data.UserIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** 局域网扫描到的一台候选节点 */
data class DiscoveredNode(
    val address: String,
    val nodeId: String,
    val name: String,
    val groupName: String,
    val hasGroup: Boolean,
    val groupTag: String = "",
)

/**
 * 节点之间的 HTTP/JSON 与图片交互。
 */
class MeshApi(private val settings: SettingsStore? = null) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val binaryMedia = "application/octet-stream".toMediaType()

    /**
     * 公开探针：这个 IP 上是不是一台 kitchen-notes 节点。
     */
    suspend fun hello(address: String, port: Int): DiscoveredNode? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("${peerBaseUrl(address, port)}/mesh/hello").get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                if (obj["app"]?.jsonPrimitive?.content != "kitchen-notes") return@withContext null
                DiscoveredNode(
                    address = normalizeAddress(address, obj["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: port),
                    nodeId = obj["nodeId"]?.jsonPrimitive?.content.orEmpty(),
                    name = obj["name"]?.jsonPrimitive?.content.orEmpty(),
                    groupName = obj["groupName"]?.jsonPrimitive?.content.orEmpty(),
                    hasGroup = obj["hasGroup"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true,
                    groupTag = obj["groupTag"]?.jsonPrimitive?.content.orEmpty(),
                )
            }
        }.getOrElse {
            Log.v(TAG, "hello $address failed: ${it.message}")
            null
        }
    }

    /** 加入的结果：家庭组 + 对端名册 */
    class JoinOutcome(val group: MeshGroup, val peers: List<Peer>)

    suspend fun join(
        target: DiscoveredNode,
        inviteCode: String,
        identity: UserIdentity,
        port: Int,
    ): JoinOutcome = withContext(Dispatchers.IO) {
        val payload = MeshWire.json.encodeToString(
            JoinRequest.serializer(),
            JoinRequest(
                nodeId = MeshCrypto.nodeId(identity.sshPublicKey),
                publicKey = identity.sshPublicKey,
                name = identity.name,
                email = identity.email,
                port = port,
                inviteCode = inviteCode,
                sealedSecret = "",
            ),
        )
        val req = Request.Builder()
            .url("${peerBaseUrl(target.address, port)}/mesh/join")
            .post(payload.toRequestBody(jsonMedia))
            .build()

        runCatching { http.newCall(req).execute() }.getOrElse {
            throw SyncError(SyncError.Kind.UNREACHABLE, it.message)
        }.use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val code = runCatching {
                    json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content
                }.getOrNull()
                throw when (resp.code) {
                    403 -> SyncError(SyncError.Kind.TOKEN_REJECTED, code)
                    409 -> SyncError(SyncError.Kind.NO_GROUP, code)
                    else -> SyncError(SyncError.Kind.JOIN_REJECTED, code ?: "HTTP ${resp.code}")
                }
            }
            val body = runCatching {
                MeshWire.json.decodeFromString(JoinResponse.serializer(), text)
            }.getOrNull() ?: throw SyncError(SyncError.Kind.BAD_RESPONSE)

            val secret = MeshCrypto.decryptFromPeer(identity.sshPrivateKeyPem, body.sealedSecret)
                ?: throw SyncError(SyncError.Kind.BAD_RESPONSE, "sealedSecret")

            val discovered = body.peers.mapNotNull { brief ->
                if (brief.nodeId.isBlank()) return@mapNotNull null
                Peer(
                    nodeId = brief.nodeId,
                    name = brief.name,
                    email = brief.email,
                    publicKey = brief.publicKey,
                    address = brief.address,
                    lastSeenAt = System.currentTimeMillis(),
                )
            }
            val responder = if (body.selfNodeId.isNotBlank() && body.selfPublicKey.isNotBlank()) {
                Peer(
                    nodeId = body.selfNodeId,
                    name = body.selfName.ifBlank { target.name },
                    email = body.selfEmail,
                    publicKey = body.selfPublicKey,
                    address = normalizeAddress(
                        target.address,
                        body.selfPort.takeIf { it > 0 } ?: port,
                    ),
                    lastSeenAt = System.currentTimeMillis(),
                )
            } else {
                null
            }
            JoinOutcome(
                group = MeshGroup(
                    name = body.groupName.ifBlank { "Kitchen" },
                    secret = secret,
                    joinedAt = System.currentTimeMillis(),
                ),
                peers = if (responder == null) discovered else discovered + responder,
            )
        }
    }

    /** 拉对端名册（Kn2 鉴权） */
    suspend fun peers(
        peer: Peer,
        identity: UserIdentity,
        secret: String,
        myPort: Int,
    ): List<Peer> = withContext(Dispatchers.IO) {
        val defaultPort = settings?.get()?.serverPort ?: myPort
        val path = "/mesh/info"
        val builder = Request.Builder()
            .url("${peerBaseUrl(peer.address, defaultPort)}$path")
            .get()
        MeshAuth.applyV2(builder, identity, secret, "GET", path, myPort)
        http.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 403) throw SyncError(SyncError.Kind.AUTH_FAILED, "HTTP 403 on $path")
            if (!resp.isSuccessful) throw SyncError(SyncError.Kind.BAD_RESPONSE, "HTTP ${resp.code} on $path")
            val info = MeshWire.decodeNodeInfo(resp.body?.string().orEmpty())
                ?: throw SyncError(SyncError.Kind.BAD_RESPONSE, "invalid NodeInfo")
            val briefs = info.peers.mapNotNull { brief ->
                if (brief.nodeId.isBlank()) return@mapNotNull null
                Peer(
                    nodeId = brief.nodeId,
                    name = brief.name,
                    email = brief.email,
                    publicKey = brief.publicKey,
                    address = brief.address,
                    lastSeenAt = System.currentTimeMillis(),
                )
            }
            val self = if (info.nodeId.isNotBlank()) {
                listOf(
                    Peer(
                        nodeId = info.nodeId,
                        name = info.name.ifBlank { peer.name },
                        email = info.email,
                        publicKey = info.publicKey,
                        address = peer.address,
                        lastSeenAt = System.currentTimeMillis(),
                    ),
                )
            } else {
                emptyList()
            }
            briefs + self
        }
    }

    // ------------------------------------------------------------ Route B 同步端点

    suspend fun manifest(
        peer: Peer,
        identity: UserIdentity,
        secret: String,
        myPort: Int,
    ): SyncManifest = withContext(Dispatchers.IO) {
        val path = "/sync/manifest"
        val text = executeJson(peer, identity, secret, myPort, "GET", path, null)
        MeshWire.decodeManifest(text)
            ?: throw SyncError(SyncError.Kind.BAD_RESPONSE, "invalid manifest")
    }

    suspend fun fetchRecords(
        peer: Peer,
        req: FetchRecordsRequest,
        identity: UserIdentity,
        secret: String,
        myPort: Int,
    ): RecordsPayload = withContext(Dispatchers.IO) {
        val path = "/sync/records/fetch"
        val text = executeJson(peer, identity, secret, myPort, "POST", path, MeshWire.encodeFetchRequest(req))
        MeshWire.decodeRecordsPayload(text)
            ?: throw SyncError(SyncError.Kind.BAD_RESPONSE, "invalid records payload")
    }

    suspend fun pushRecords(
        peer: Peer,
        payload: RecordsPayload,
        identity: UserIdentity,
        secret: String,
        myPort: Int,
    ): PushRecordsResponse = withContext(Dispatchers.IO) {
        val path = "/sync/records/push"
        val text = executeJson(peer, identity, secret, myPort, "POST", path, MeshWire.encodeRecordsPayload(payload))
        MeshWire.decodePushResponse(text)
            ?: throw SyncError(SyncError.Kind.BAD_RESPONSE, "invalid push response")
    }

    suspend fun downloadImage(
        peer: Peer,
        relPath: String,
        identity: UserIdentity,
        secret: String,
        myPort: Int,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val defaultPort = settings?.get()?.serverPort ?: myPort
        val path = "/sync/image"
        val encoded = URLEncoder.encode(relPath, "UTF-8")
        val builder = Request.Builder()
            .url("${peerBaseUrl(peer.address, defaultPort)}$path?path=$encoded")
            .get()
        MeshAuth.applyV2(builder, identity, secret, "GET", path, myPort)
        try {
            http.newCall(builder.build()).execute().use { resp ->
                when (resp.code) {
                    200 -> resp.body?.bytes()
                    404 -> null
                    403 -> throw SyncError(SyncError.Kind.AUTH_FAILED, "HTTP 403 image $relPath")
                    else -> throw SyncError(SyncError.Kind.FETCH_FAILED, "HTTP ${resp.code} image $relPath")
                }
            }
        } catch (e: SyncError) {
            throw e
        } catch (e: IOException) {
            throw SyncError(SyncError.Kind.UNREACHABLE, e.message)
        }
    }

    suspend fun uploadImage(
        peer: Peer,
        relPath: String,
        bytes: ByteArray,
        identity: UserIdentity,
        secret: String,
        myPort: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        val defaultPort = settings?.get()?.serverPort ?: myPort
        val path = "/sync/image"
        val encoded = URLEncoder.encode(relPath, "UTF-8")
        val builder = Request.Builder()
            .url("${peerBaseUrl(peer.address, defaultPort)}$path?path=$encoded")
            .post(bytes.toRequestBody(binaryMedia))
        MeshAuth.applyV2(builder, identity, secret, "POST", path, myPort)
        try {
            http.newCall(builder.build()).execute().use { resp ->
                when {
                    resp.isSuccessful -> true
                    resp.code == 403 -> throw SyncError(SyncError.Kind.AUTH_FAILED, "HTTP 403 upload $relPath")
                    else -> throw SyncError(SyncError.Kind.PUSH_FAILED, "HTTP ${resp.code} upload $relPath")
                }
            }
        } catch (e: SyncError) {
            throw e
        } catch (e: IOException) {
            throw SyncError(SyncError.Kind.UNREACHABLE, e.message)
        }
    }

    private fun executeJson(
        peer: Peer,
        identity: UserIdentity,
        secret: String,
        myPort: Int,
        method: String,
        path: String,
        jsonBody: String?,
    ): String {
        val defaultPort = settings?.get()?.serverPort ?: myPort
        val url = "${peerBaseUrl(peer.address, defaultPort)}$path"
        val builder = Request.Builder().url(url)
        if (method == "POST") {
            builder.post((jsonBody ?: "{}").toRequestBody(jsonMedia))
        } else {
            builder.get()
        }
        MeshAuth.applyV2(builder, identity, secret, method, path, myPort)
        try {
            http.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.code == 403) {
                    throw SyncError(SyncError.Kind.AUTH_FAILED, "HTTP 403 on $path")
                }
                if (!resp.isSuccessful) {
                    val kind = if (path.contains("push")) SyncError.Kind.PUSH_FAILED else SyncError.Kind.FETCH_FAILED
                    throw SyncError(kind, "HTTP ${resp.code} on $path")
                }
                return text
            }
        } catch (e: SyncError) {
            throw e
        } catch (e: IOException) {
            throw SyncError(SyncError.Kind.UNREACHABLE, e.message)
        }
    }

    private fun normalizeAddress(host: String, port: Int): String =
        if (host.contains(":")) host else "$host:$port"

    private companion object {
        const val TAG = "MeshApi"
    }
}
