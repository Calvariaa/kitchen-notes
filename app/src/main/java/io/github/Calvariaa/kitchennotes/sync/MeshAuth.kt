package io.github.Calvariaa.kitchennotes.sync

import io.github.Calvariaa.kitchennotes.data.UserIdentity
import java.net.URLEncoder

/**
 * 生成对端请求要带的签名头。
 *
 * 客户端与服务端共用同一份签名格式，所以放在这里而不是各自实现 ——
 * 两边一旦漂移（少一个换行、时间单位错一个零），表现是清一色 403，
 * 而 403 看不出是哪一步不匹配，排查要从头读两个文件。
 */
object MeshAuth {

    const val HEADER_PORT = "X-Kn-Port"
    const val HEADER_NAME = "X-Kn-Name"

    /**
     * `Authorization: Kn1 <nodeId> <timeMs> <nonce> <sig>`
     *
     * 用自定义 scheme 而不是 Basic/Bearer：git 客户端会把未知 scheme 原样转发，
     * Basic 在某些实现里会被强制 base64 重编码，Bearer 容易被中间件替换。
     */
    fun header(identity: UserIdentity, scope: String): Map<String, String> {
        val timeMs = System.currentTimeMillis()
        val nonce = MeshCrypto.randomNonce()
        val sig = MeshCrypto.sign(identity.sshPrivateKeyPem, scope, timeMs, nonce) ?: return emptyMap()
        val nodeId = MeshCrypto.nodeId(identity.sshPublicKey)
        return mapOf("Authorization" to "Kn1 $nodeId $timeMs $nonce $sig")
    }

    /** 给 OkHttp 请求用（JSON 端点） */
    fun apply(builder: okhttp3.Request.Builder, identity: UserIdentity, scope: String) {
        header(identity, scope).forEach { (k, v) -> builder.addHeader(k, v) }
    }

    /**
     * Kn2 共享家庭密钥 HMAC 鉴权头 + 自报监听端口与名称。
     * `Authorization: Kn2 <nodeId> <timeMs> <nonce> <macHex>`
     */
    fun headersV2(
        identity: UserIdentity,
        secret: String,
        method: String,
        path: String,
        listenPort: Int,
    ): Map<String, String> {
        val nodeId = MeshCrypto.nodeId(identity.sshPublicKey)
        val timeMs = System.currentTimeMillis()
        val nonce = MeshCrypto.randomNonce()
        val mac = MeshCrypto.signV2(secret, method, path, nodeId, timeMs, nonce)
        val out = LinkedHashMap<String, String>(3)
        out["Authorization"] = "Kn2 $nodeId $timeMs $nonce $mac"
        if (listenPort in 1..65535) {
            out[HEADER_PORT] = listenPort.toString()
        }
        if (identity.name.isNotBlank()) {
            out[HEADER_NAME] = URLEncoder.encode(identity.name, "UTF-8")
        }
        return out
    }

    fun applyV2(
        builder: okhttp3.Request.Builder,
        identity: UserIdentity,
        secret: String,
        method: String,
        path: String,
        listenPort: Int,
    ) {
        headersV2(identity, secret, method, path, listenPort).forEach { (k, v) ->
            builder.header(k, v)
        }
    }
}
