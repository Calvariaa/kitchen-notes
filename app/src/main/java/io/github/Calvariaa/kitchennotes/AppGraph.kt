package io.github.Calvariaa.kitchennotes

import android.app.Application
import io.github.Calvariaa.kitchennotes.data.AppSettings
import io.github.Calvariaa.kitchennotes.data.Peer
import io.github.Calvariaa.kitchennotes.data.RecipeRepository
import io.github.Calvariaa.kitchennotes.data.SettingsStore
import io.github.Calvariaa.kitchennotes.data.UserIdentity
import io.github.Calvariaa.kitchennotes.sync.LanDiscovery
import io.github.Calvariaa.kitchennotes.sync.MeshCrypto
import io.github.Calvariaa.kitchennotes.sync.MeshGroupManager
import io.github.Calvariaa.kitchennotes.sync.MeshServer
import io.github.Calvariaa.kitchennotes.sync.MeshSync
import io.github.Calvariaa.kitchennotes.sync.PeerRegistry
import io.github.Calvariaa.kitchennotes.sync.SshKeyFactory
import io.github.Calvariaa.kitchennotes.sync.SyncError
import io.github.Calvariaa.kitchennotes.sync.SyncResult
import io.github.Calvariaa.kitchennotes.sync.SyncStore
import io.github.Calvariaa.kitchennotes.update.ApkDownloader
import io.github.Calvariaa.kitchennotes.update.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 手写的服务定位器。
 */
class AppGraph(private val app: Application) {

    val baseContext: android.content.Context get() = app

    val settings = SettingsStore(app)
    val recipes = RecipeRepository(app)
    val menus = io.github.Calvariaa.kitchennotes.data.MenuRepository(app)

    val syncStore = SyncStore(app)
    val peerRegistry = PeerRegistry(settings)
    val lanDiscovery = LanDiscovery(app, settings)

    /** 每台设备都跑同一个 HTTP/JSON 对等节点服务端 */
    val meshServer = MeshServer(app, settings, syncStore, peerRegistry)

    val meshSync = MeshSync(app, settings, syncStore, peerRegistry, lanDiscovery)
    val groupManager = MeshGroupManager(app, settings, peerRegistry, meshServer, meshSync)

    val updateChecker = UpdateChecker()
    val apkDownloader = ApkDownloader()

    fun identity(): UserIdentity? = settings.identity()

    /** 本机 nodeId（SSH 公钥指纹）。没有身份时返回空串 */
    fun selfNodeId(): String = identity()?.let { MeshCrypto.nodeId(it.sshPublicKey) }.orEmpty()

    /**
     * 首次启动或身份缺失时生成身份。
     */
    suspend fun ensureIdentity(name: String, email: String): UserIdentity {
        val existing = settings.identity()
        val keepKey = existing != null &&
            existing.sshPrivateKeyPem.isNotBlank() &&
            existing.email == email

        val (priv, pub) = if (keepKey) {
            existing!!.sshPrivateKeyPem to existing.sshPublicKey
        } else {
            withContext(Dispatchers.Default) {
                SshKeyFactory.generateKeyPair(email.ifBlank { "dish@localhost" })
            }
        }

        val identity = UserIdentity(
            name = name.ifBlank { "厨友" },
            email = email.ifBlank { "dish@local" },
            sshPrivateKeyPem = priv,
            sshPublicKey = pub,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
        )
        settings.saveIdentity(identity)
        return identity
    }

    /** 一次同步：和所有在线对端交换数据 */
    suspend fun sync(silent: Boolean = true): SyncResult {
        val identity = identity() ?: throw SyncError(SyncError.Kind.NO_IDENTITY)
        val group = settings.group() ?: throw SyncError(SyncError.Kind.NO_GROUP)
        return meshSync.syncAll(identity, group, selfNodeId(), silent)
    }

    fun peers(): List<Peer> = peerRegistry.all()

    fun localSettings(): AppSettings = settings.get()
}
