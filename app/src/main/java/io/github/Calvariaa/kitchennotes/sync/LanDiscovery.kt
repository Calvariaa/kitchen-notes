package io.github.Calvariaa.kitchennotes.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.Calvariaa.kitchennotes.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * 局域网节点发现：
 *  1. 优先通过 `ConnectivityManager` 拿到当前 WiFi/有线活跃网络所在的 `/24` 网段，
 *     再补充物理局域网网卡，过滤掉蜂窝/VPN/虚拟网卡（如 `rmnet*`、`tun*`），避免被 `.take(512)` 挤掉；
 *  2. 并发 TCP 探活后，并发打 `/mesh/hello` 识别节点和所属 `groupTag`。
 */
class LanDiscovery(private val ctx: Context, private val settings: SettingsStore) {

    private val api by lazy { MeshApi(settings) }

    suspend fun scan(
        selfNodeId: String = "",
        portOverride: Int? = null,
    ): List<DiscoveredNode> = coroutineScope {
        val port = portOverride ?: settings.get().serverPort
        val subnets = localSubnets()
        if (subnets.isEmpty()) return@coroutineScope emptyList()

        val targets = subnets.flatMap { (prefix, ownSuffix) ->
            (1..254).filter { it != ownSuffix }.map { "$prefix.$it" }
        }.distinct().take(512)

        val alive = targets.chunked(48).flatMap { chunk ->
            chunk.map { ip -> async(Dispatchers.IO) { probe(ip, port) } }.awaitAll()
        }.filterNotNull()

        alive.chunked(16).flatMap { chunk ->
            chunk.map { address ->
                async(Dispatchers.IO) {
                    withTimeoutOrNull(2500) { api.hello(address, port) }
                }
            }.awaitAll()
        }.filterNotNull()
            .distinctBy { it.nodeId.ifBlank { it.address } }
    }

    private fun probe(ip: String, port: Int): String? = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, port), 250)
            ip
        }
    }.getOrNull()

    private fun localSubnets(): List<Pair<String, Int>> {
        val ordered = LinkedHashSet<Pair<String, Int>>()

        // 1. 优先取当前活跃 WiFi / 有线网络的 IPv4 地址所在 /24 网段
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = cm?.getNetworkCapabilities(net)
            val isLan = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            if (isLan) {
                cm?.getLinkProperties(net)?.linkAddresses?.forEach { la ->
                    val addr = la.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        subnetPair(addr.hostAddress)?.let { ordered += it }
                    }
                }
            }
        }

        // 2. 枚举网卡补充热点 / USB / 多网卡场景，过滤蜂窝、VPN 和虚拟接口
        val candidates = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !isIgnoredInterface(it.name) }
                .flatMap { nif ->
                    nif.inetAddresses.toList()
                        .filterIsInstance<Inet4Address>()
                        .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }
                        .mapNotNull { addr ->
                            val pair = subnetPair(addr.hostAddress) ?: return@mapNotNull null
                            Triple(nif.name.orEmpty(), addr, pair)
                        }
                }
                .sortedWith(
                    compareByDescending<Triple<String, Inet4Address, Pair<String, Int>>> { isPreferredLanName(it.first) }
                        .thenByDescending { it.second.isSiteLocalAddress },
                )
                .map { it.third }
        }.getOrDefault(emptyList())

        ordered.addAll(candidates)
        return ordered.toList()
    }

    private fun subnetPair(host: String?): Pair<String, Int>? {
        val parts = host?.split('.') ?: return null
        if (parts.size != 4) return null
        val suffix = parts[3].toIntOrNull() ?: return null
        return "${parts[0]}.${parts[1]}.${parts[2]}" to suffix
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
        val IGNORED_IFACE_PREFIXES = listOf(
            "rmnet", "ccmni", "tun", "tap", "ppp", "pdp", "dummy", "lo", "v4-", "r_rmnet", "clat",
        )
    }
}
