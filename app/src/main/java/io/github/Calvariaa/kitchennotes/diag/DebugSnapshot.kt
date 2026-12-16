package io.github.Calvariaa.kitchennotes.diag

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Build
import io.github.Calvariaa.kitchennotes.AppGraph
import io.github.Calvariaa.kitchennotes.BuildConfig
import io.github.Calvariaa.kitchennotes.data.Paths
import io.github.Calvariaa.kitchennotes.sync.MeshCrypto
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「一次性体检报告」：把排查同步问题需要的环境事实一次全拿到。
 */
object DebugSnapshot {

    private const val MAX_PEERS = 12

    fun build(ctx: Context, graph: AppGraph): String {
        val settings = runCatching { graph.settings.get() }.getOrNull()
        val identity = runCatching { graph.settings.identity() }.getOrNull()
        val group = runCatching { graph.settings.group() }.getOrNull()
        val peers = runCatching { graph.peerRegistry.all() }.getOrDefault(emptyList())

        val sb = StringBuilder()
        sb.line("===== Kitchen Notes 诊断 =====")
        sb.line("生成时间: ${stamp()}")
        sb.line("")

        // ---------------- 版本 / 设备 ----------------
        sb.section("版本与设备")
        sb.kv("app", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.kv("package", BuildConfig.APPLICATION_ID)
        sb.kv("android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.kv("device", "${Build.MANUFACTURER} ${Build.MODEL}")
        sb.kv("abi", Build.SUPPORTED_ABIS.joinToString(","))
        sb.kv("locale", Locale.getDefault().toLanguageTag())
        sb.kv("时区", java.util.TimeZone.getDefault().id)
        sb.kv("语言设置", settings?.language ?: "?")
        sb.line("")

        // ---------------- 网络 ----------------
        sb.section("网络")
        sb.kv("配置端口", settings?.serverPort?.toString() ?: "?")
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = cm?.getNetworkCapabilities(net)
            sb.kv("wifi", caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)?.toString() ?: "?")
            sb.kv("有线", caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)?.toString() ?: "?")
            sb.kv("已验证联网", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)?.toString() ?: "?")
            val lp: LinkProperties? = cm?.getLinkProperties(net)
            sb.kv("本机地址", lp?.linkAddresses?.joinToString(",") { it.address.hostAddress ?: "?" } ?: "?")
            sb.kv("路由", lp?.routes?.joinToString(",") { it.toString() } ?: "?")
            lp?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address }?.let {
                sb.kv("网段 /24", "${it.address.hostAddress?.substringBeforeLast('.')}.0/24")
            }
        }.onFailure { sb.kv("网络", "不可用: ${it.javaClass.simpleName}") }
        runCatching { sb.kv("节点监听地址", graph.meshServer.addresses().joinToString(",").ifBlank { "<无>" }) }
        sb.line("")

        // ---------------- 身份 / 家庭 ----------------
        sb.section("身份与家庭组")
        sb.kv("用户名", identity?.name ?: "<无身份>")
        sb.kv("邮箱", identity?.email ?: "?")
        sb.kv(
            "nodeId",
            identity?.let { MeshCrypto.nodeId(it.sshPublicKey) }?.ifBlank { "<公钥为空>" } ?: "?",
        )
        sb.kv("有私钥", identity?.sshPrivateKeyPem?.isNotBlank()?.toString() ?: "?")
        sb.kv("家庭组", group?.name ?: "<未加入>")
        sb.kv("家庭密钥", if (group?.secret.isNullOrBlank()) "<空>" else "已配置(${group?.secret?.length} 字符)")
        sb.kv("加入码", group?.takeIf { it.secret.isNotBlank() }?.let { MeshCrypto.inviteCode(it.secret) } ?: "<无>")
        sb.kv("加入时间", group?.joinedAt?.takeIf { it > 0 }?.let { stamp(it) } ?: "?")
        sb.line("")

        // ---------------- 名册 ----------------
        sb.section("对端名册 (${peers.size})")
        peers.take(MAX_PEERS).forEachIndexed { idx, p ->
            sb.kv(
                "#${idx + 1}",
                "name=${p.name.ifBlank { "?" }} addr=${p.address.ifBlank { "?" }} " +
                    "seen=${p.lastSeenAt.takeIf { it > 0 }?.let { stamp(it) } ?: "?"} " +
                    "synced=${p.synced} node=${p.nodeId.take(24)}…",
            )
        }
        if (peers.isEmpty()) sb.line("  <空名册：这台设备还没见过任何对端>")
        sb.line("")

        // ---------------- 同步引擎与本地存储 ----------------
        sb.section("同步引擎 (Route B)")
        sb.kv("协议", "v3 (HTTP+JSON 增量同步 + Kn2 HMAC)")
        sb.kv("服务端运行中", graph.meshServer.running.toString())
        sb.kv("实际监听端口", graph.meshServer.listeningPort.toString())
        graph.meshServer.lastError?.let { err ->
            sb.kv("最近服务错误", "${err.kind} ${err.detail.orEmpty()} ${err.hint.orEmpty()}".trim())
        }
        runCatching { sb.filesSummary(ctx, graph) }
        runCatching { sb.conflictBackups(ctx) }
        sb.line("")

        // ---------------- 同步策略 ----------------
        sb.section("同步策略")
        sb.kv("自动同步", settings?.autoSyncMinutes?.let { if (it <= 0) "关闭" else "每 $it 分钟" } ?: "?")
        sb.kv("启动同步", settings?.syncOnLaunch?.toString() ?: "?")
        sb.kv("编辑后推送", settings?.pushAfterEdit?.toString() ?: "?")
        sb.kv("后台保持在线", settings?.keepOnlineInBackground?.toString() ?: "?")
        sb.line("")
        return sb.toString()
    }

    private fun StringBuilder.section(title: String) {
        line("--- $title ---")
    }

    private fun StringBuilder.kv(key: String, value: String) {
        line("  $key: $value")
    }

    private fun StringBuilder.line(text: String) {
        append(text).append('\n')
    }

    private fun stamp(at: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(at))

    private fun StringBuilder.filesSummary(ctx: Context, graph: AppGraph) {
        val root = Paths.root(ctx)
        val (baseDishes, baseMenus) = graph.syncStore.baseCounts()
        line("目录统计:")
        listOf(
            "repo/dishes" to File(Paths.repo(ctx), "dishes"),
            "repo/menus" to File(Paths.repo(ctx), "menus"),
            "repo/images" to File(Paths.repo(ctx), "images"),
            "conflicts" to File(root, "conflicts"),
            "store" to root,
        ).forEach { (name, dir) ->
            val n = graph.syncStore.countFiles(dir)
            line("  $name: ${if (n < 0) "<不存在>" else "$n 个文件"}")
        }
        line("  sync_base: dishes=${baseDishes.coerceAtLeast(0)} menus=${baseMenus.coerceAtLeast(0)}")
    }

    private fun StringBuilder.conflictBackups(ctx: Context) {
        val dir = File(Paths.root(ctx), "conflicts")
        if (!dir.exists()) return
        val files = dir.listFiles()?.sortedByDescending { it.name } ?: return
        if (files.isEmpty()) return
        line("冲突备份 (${files.size}):")
        files.take(MAX_PEERS).forEach { line("  ${it.name} (${it.length()} B)") }
    }
}
