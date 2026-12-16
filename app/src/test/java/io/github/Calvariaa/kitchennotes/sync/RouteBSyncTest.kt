package io.github.Calvariaa.kitchennotes.sync

import io.github.Calvariaa.kitchennotes.data.Ingredient
import io.github.Calvariaa.kitchennotes.data.MealSlot
import io.github.Calvariaa.kitchennotes.data.Menu
import io.github.Calvariaa.kitchennotes.data.MenuItem
import io.github.Calvariaa.kitchennotes.data.MeshGroup
import io.github.Calvariaa.kitchennotes.data.Peer
import io.github.Calvariaa.kitchennotes.data.Recipe
import io.github.Calvariaa.kitchennotes.data.UserIdentity
import io.github.Calvariaa.kitchennotes.data.sharedJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RouteBSyncTest {

    private val nodes = mutableListOf<TestNode>()
    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() = runBlocking {
        nodes.forEach { runCatching { it.server.stop() } }
        nodes.clear()
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private suspend fun createNode(name: String, email: String = "$name@local"): TestNode {
        val dir = Files.createTempDirectory("kn-test-$name-").toFile()
        tempDirs += dir
        val (priv, pub) = SshKeyFactory.generateKeyPair(email)
        val identity = UserIdentity(
            name = name,
            email = email,
            sshPrivateKeyPem = priv,
            sshPublicKey = pub,
            createdAt = 1000L,
        )
        val syncStore = SyncStore(dir)
        var memPeers = emptyList<Peer>()
        val peers = PeerRegistry(
            loadFn = { memPeers },
            saveFn = { memPeers = it },
            allowLoopback = true,
        )
        val server = MeshServer(
            syncStore = syncStore,
            peers = peers,
            portProvider = { 0 },
            deviceNameProvider = { name },
            appVersionProvider = { "test" },
            allowLoopback = true,
        )
        val api = MeshApi(null)
        val sync = MeshSync(
            syncStore = syncStore,
            peers = peers,
            api = api,
            myPortProvider = { server.listeningPort },
            lanDiscovery = null,
        )
        val node = TestNode(dir, identity, syncStore, peers, server, api, sync)
        nodes += node
        return node
    }

    private suspend fun TestNode.startHost(groupName: String = "Family"): MeshGroup {
        val g = MeshGroup(name = groupName, secret = MeshCrypto.newSecret(), joinedAt = 1000L)
        group = g
        server.start(identity, g)
        server.updateGroup(g)
        return g
    }

    private suspend fun TestNode.joinHost(host: TestNode) {
        val g = host.group ?: error("host has no group")
        val code = MeshCrypto.inviteCode(g.secret)
        // 先起本地临时端口再入组，以拿到真实的 ephemeral port（保证不同节点端口不同）
        server.start(identity, MeshGroup("", ""))
        val target = DiscoveredNode(
            address = "127.0.0.1:${host.server.listeningPort}",
            nodeId = host.nodeId,
            name = host.identity.name,
            groupName = g.name,
            hasGroup = true,
            groupTag = MeshCrypto.groupTag(g.secret),
        )
        val outcome = api.join(target, code, identity, server.listeningPort)
        group = outcome.group
        server.updateGroup(outcome.group)
        peers.mergeRemote(outcome.peers, nodeId)
    }

    private fun writeDish(node: TestNode, recipe: Recipe) {
        val file = File(node.syncStore.dishesDir, "${recipe.id}.json")
        file.parentFile?.mkdirs()
        file.writeText(sharedJson.encodeToString(Recipe.serializer(), recipe))
    }

    private fun readDish(node: TestNode, id: String): Recipe? {
        val raw = node.syncStore.readRecord(ConflictEntry.Kind.DISH, id) ?: return null
        return sharedJson.decodeFromString(Recipe.serializer(), raw)
    }

    private fun writeMenu(node: TestNode, menu: Menu) {
        val file = File(node.syncStore.menusDir, "${menu.id}.json")
        file.parentFile?.mkdirs()
        file.writeText(sharedJson.encodeToString(Menu.serializer(), menu))
    }

    private fun readMenu(node: TestNode, id: String): Menu? {
        val raw = node.syncStore.readRecord(ConflictEntry.Kind.MENU, id) ?: return null
        return sharedJson.decodeFromString(Menu.serializer(), raw)
    }

    private fun sampleRecipe(
        id: String,
        title: String,
        summary: String = "classic",
        tips: List<String> = listOf("hot pan"),
        updatedAt: Long = 1000L,
        deleted: Boolean = false,
        coverImage: String = "",
    ) = Recipe(
        id = id,
        title = title,
        summary = summary,
        ingredients = listOf(Ingredient("Egg", "2")),
        tips = tips,
        coverImage = coverImage,
        images = if (coverImage.isNotBlank()) listOf(coverImage) else emptyList(),
        createdAt = 1000L,
        updatedAt = updatedAt,
        deleted = deleted,
    )

    // ------------------------------------------------------------ 1. 双向同步（菜谱 + 菜单 + 图片）

    @Test
    fun twoNodeJoinAndBidirectionalSync() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        a.startHost("Kitchen")

        val imgA = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val imgARel = "images/2026/12/aaaa1111.jpg"
        a.syncStore.writeImage(imgARel, imgA)
        writeDish(a, sampleRecipe("d1", "Tomato Egg", coverImage = imgARel))
        writeMenu(
            a,
            Menu(
                id = "m1",
                date = "2026-12-16",
                slot = MealSlot.DINNER,
                items = listOf(MenuItem("d1", "Tomato Egg")),
                createdAt = 1000L,
                updatedAt = 1500L,
            ),
        )

        b.joinHost(a)
        val imgB = byteArrayOf(9, 10, 11, 12, 13, 14)
        val imgBRel = "images/2026/12/bbbb2222.jpg"
        b.syncStore.writeImage(imgBRel, imgB)
        writeDish(b, sampleRecipe("d2", "Beef Stew", coverImage = imgBRel))
        writeMenu(
            b,
            Menu(
                id = "m2",
                date = "2026-12-16",
                slot = MealSlot.LUNCH,
                items = listOf(MenuItem("d2", "Beef Stew")),
                createdAt = 1000L,
                updatedAt = 1600L,
            ),
        )

        val res = b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)
        assertTrue(res.pulledCommits >= 2)
        assertTrue(res.pushedCommits >= 2)

        assertEquals("Tomato Egg", readDish(b, "d1")?.title)
        assertEquals("Beef Stew", readDish(a, "d2")?.title)
        assertEquals(MealSlot.DINNER, readMenu(b, "m1")?.slot)
        assertEquals(MealSlot.LUNCH, readMenu(a, "m2")?.slot)
        assertArrayEquals(imgA, b.syncStore.readImage(imgARel))
        assertArrayEquals(imgB, a.syncStore.readImage(imgBRel))
    }

    // ------------------------------------------------------------ 2. 并发改不同字段：三方自动合并

    @Test
    fun concurrentDifferentFieldsAutoMerge() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        a.startHost()
        val base = sampleRecipe("d1", "Kung Pao", summary = "base summary", tips = listOf("base tip"), updatedAt = 1000L)
        writeDish(a, base)
        b.joinHost(a)
        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)

        // 离线分别改不同字段
        writeDish(a, base.copy(summary = "Alice edited summary", updatedAt = 2000L))
        writeDish(b, base.copy(tips = listOf("Bob edited tip"), updatedAt = 2100L))

        val res = b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)
        assertFalse(res.conflictReport.needsAttention)

        val onA = readDish(a, "d1")!!
        val onB = readDish(b, "d1")!!
        assertEquals("Alice edited summary", onA.summary)
        assertEquals(listOf("Bob edited tip"), onA.tips)
        assertEquals("Alice edited summary", onB.summary)
        assertEquals(listOf("Bob edited tip"), onB.tips)
    }

    // ------------------------------------------------------------ 3. 本机较新同字段冲突不死锁（原 MERGING 死锁场景）

    @Test
    fun concurrentSameFieldLocalNewerConvergesWithoutDeadlock() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        a.startHost()
        val base = sampleRecipe("d1", "Mapo Tofu", summary = "base", updatedAt = 1000L)
        writeDish(a, base)
        b.joinHost(a)
        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)

        // 本机 B 更新，对端 A 较旧，改同一字段
        writeDish(a, base.copy(summary = "Alice older", updatedAt = 2000L))
        writeDish(b, base.copy(summary = "Bob newer", updatedAt = 3000L))

        val res = b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)
        assertTrue(res.conflictReport.needsAttention)
        assertEquals("Bob newer", readDish(b, "d1")?.summary)
        assertEquals("Bob newer", readDish(a, "d1")?.summary)
        assertTrue((b.syncStore.conflictsDir.listFiles()?.size ?: 0) >= 1)

        // 后续再次修改仍能继续同步（无死锁）
        writeDish(b, readDish(b, "d1")!!.copy(summary = "Bob v3", updatedAt = 4000L))
        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)
        assertEquals("Bob v3", readDish(a, "d1")?.summary)
    }

    // ------------------------------------------------------------ 4. updatedAt 打平时的对称收敛

    @Test
    fun concurrentEqualUpdatedAtTieBreakConverges() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        a.startHost()
        val base = sampleRecipe("d1", "Noodles", summary = "base", updatedAt = 1000L)
        writeDish(a, base)
        b.joinHost(a)
        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)

        writeDish(a, base.copy(summary = "Alpha", updatedAt = 5000L))
        writeDish(b, base.copy(summary = "Beta", updatedAt = 5000L))

        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)
        val rawA1 = a.syncStore.readRecord(ConflictEntry.Kind.DISH, "d1")!!
        val rawB1 = b.syncStore.readRecord(ConflictEntry.Kind.DISH, "d1")!!
        assertEquals(ConflictResolver.contentHash(rawA1), ConflictResolver.contentHash(rawB1))
        assertEquals(rawA1, rawB1)

        // 再由另一端发起一次，必须保持完全幂等不来回覆盖
        a.sync.syncAll(a.identity, a.group!!, a.nodeId, silent = false)
        assertEquals(rawA1, a.syncStore.readRecord(ConflictEntry.Kind.DISH, "d1"))
        assertEquals(rawB1, b.syncStore.readRecord(ConflictEntry.Kind.DISH, "d1"))
    }

    // ------------------------------------------------------------ 5. 双向墓碑删除传播

    @Test
    fun softDeletePropagatesBidirectionally() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        a.startHost()
        writeDish(a, sampleRecipe("d1", "Soup", updatedAt = 1000L))
        writeMenu(a, Menu(id = "m1", date = "2026-12-16", slot = MealSlot.BREAKFAST, createdAt = 1000L, updatedAt = 1000L))
        b.joinHost(a)
        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)

        writeDish(a, readDish(a, "d1")!!.copy(deleted = true, updatedAt = 2000L))
        writeMenu(b, readMenu(b, "m1")!!.copy(deleted = true, updatedAt = 2500L))

        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)
        assertTrue(readDish(b, "d1")!!.deleted)
        assertTrue(readMenu(a, "m1")!!.deleted)
    }

    // ------------------------------------------------------------ 6. 三节点：A 离线后未曾直连的 C 直接连 B 不报 403

    @Test
    fun threeNodeMeshWithoutPriorIntroduction() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        val c = createNode("Carol")
        a.startHost("Home")

        // B 先加入 A，此时 B 的名册里没有 C
        b.joinHost(a)
        // C 后加入 A，此时从 A 的名册拿到 B 的地址，但 B 根本还不认识 C
        c.joinHost(a)
        assertNull(b.peers.find(c.nodeId))

        // 关闭 A
        a.server.stop()

        // 把 A 踢掉只留 B，模拟直接连通在线的 B
        c.peers.remove(a.nodeId)
        writeDish(c, sampleRecipe("d-carol", "Carol Cake", updatedAt = 3000L))
        writeDish(b, sampleRecipe("d-bob", "Bob Roast", updatedAt = 3100L))

        val res = c.sync.syncAll(c.identity, c.group!!, c.nodeId, silent = false)
        assertEquals(1, res.peersReached)
        assertEquals("Bob Roast", readDish(c, "d-bob")?.title)
        assertEquals("Carol Cake", readDish(b, "d-carol")?.title)
        // B 应该已经通过 Kn2 鉴权自动把 C 登记进自己的名册
        assertNotNull(b.peers.find(c.nodeId))
    }

    // ------------------------------------------------------------ 7. 同邮箱多设备互不覆盖

    @Test
    fun sameEmailMultipleDevicesNotOverwritten() = runBlocking {
        val node = createNode("Holder")
        val p1 = Peer(nodeId = "SHA256:deviceOne", name = "Phone1", email = "shared@home.local", address = "192.168.1.10:7411")
        val p2 = Peer(nodeId = "SHA256:deviceTwo", name = "Phone2", email = "shared@home.local", address = "192.168.1.11:7411")

        node.peers.upsert(p1)
        node.peers.upsert(p2)
        node.peers.mergeRemote(listOf(p1, p2), selfNodeId = node.nodeId)

        val all = node.peers.all()
        assertEquals(2, all.size)
        assertNotNull(node.peers.find(p1.nodeId))
        assertNotNull(node.peers.find(p2.nodeId))
    }

    // ------------------------------------------------------------ 8. 重启服务保留密钥与名册

    @Test
    fun serverRestartPreservesGroupAndPeers() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        val g = a.startHost()
        b.joinHost(a)

        val peersBefore = a.peers.all()
        assertTrue(peersBefore.any { it.nodeId == b.nodeId })

        a.server.restart(a.identity, g)
        assertTrue(a.server.running)
        assertEquals(g.secret, a.group?.secret)
        assertEquals(peersBefore.map { it.nodeId }, a.peers.all().map { it.nodeId })

        // B 用新端口更新地址或直接同步 A（若 A 换端口了更新一下）
        b.peers.updateAddress(a.nodeId, "127.0.0.1:${a.server.listeningPort}")
        writeDish(a, sampleRecipe("d-after-restart", "Dumplings", updatedAt = 4000L))
        val res = b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)
        assertEquals(1, res.peersReached)
        assertEquals("Dumplings", readDish(b, "d-after-restart")?.title)
    }

    // ------------------------------------------------------------ 9. 不同端口通过 X-Kn-Port 正确保留与回连

    @Test
    fun differentListenPortsPreservedViaHeader() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        a.startHost()
        b.joinHost(a)

        val portA = a.server.listeningPort
        val portB = b.server.listeningPort
        assertNotEquals(portA, portB)

        // 清空 A 上记录的 B，模拟 B 首次以 Kn2 主动连 A
        a.peers.clear()
        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)

        val bOnA = a.peers.find(b.nodeId)
        assertNotNull(bOnA)
        assertEquals("127.0.0.1:$portB", bOnA!!.address)

        // A 用登记到的 B 端口回连 B 必须成功
        writeDish(a, sampleRecipe("d-from-a", "A Pie", updatedAt = 5000L))
        val resA = a.sync.syncAll(a.identity, a.group!!, a.nodeId, silent = false)
        assertEquals(1, resA.peersReached)
        assertEquals("A Pie", readDish(b, "d-from-a")?.title)
    }

    // ------------------------------------------------------------ 10. selfNodeId 永不污染名册

    @Test
    fun selfNodeIdNeverPollutesPeers() = runBlocking {
        val a = createNode("Alice")
        val b = createNode("Bob")
        a.startHost()
        b.joinHost(a)

        // 让 A 名册里也有 B，然后互相跑几轮包含 /mesh/info 的同步
        b.sync.syncAll(b.identity, b.group!!, b.nodeId, silent = false)
        a.sync.syncAll(a.identity, a.group!!, a.nodeId, silent = false)

        assertFalse(a.peers.all().any { it.nodeId == a.nodeId })
        assertFalse(b.peers.all().any { it.nodeId == b.nodeId })
    }

    // ------------------------------------------------------------ 11. ConflictResolver 对称裁决与删键空安全

    @Test
    fun conflictResolverArbitrateTieAndFieldDeletion() {
        // 11a. arbitrate 打平且 theirs 胜出时，返回文本必须是 theirs 的正文而不是 ours
        val conflictText = """
            {
              "id": "r1",
            <<<<<<< HEAD
              "summary": "AAA",
              "updatedAt": 1000
            =======
              "summary": "ZZZ",
              "updatedAt": 1000
            >>>>>>> peer
            }
        """.trimIndent()
        val res = ConflictResolver.arbitrate(conflictText, oursKey = "0001", theirsKey = "9999")
        assertNotNull(res)
        assertFalse(res!!.oursKept)
        assertTrue(res.text.contains("ZZZ"))

        // 11b. mergeThreeWay 一侧删除字段不触发 NPE，且保留删除
        val base = """{"id":"r1","summary":"keep","extra":"remove-me","updatedAt":1000}"""
        val ours = """{"id":"r1","summary":"keep","extra":"remove-me","updatedAt":1500}"""
        val theirs = """{"id":"r1","summary":"keep","updatedAt":2000}"""
        val merged1 = ConflictResolver.mergeThreeWay(ours, base, theirs)
        assertNotNull(merged1)
        assertFalse(merged1!!.text.contains("extra"))

        val merged2 = ConflictResolver.mergeThreeWay(theirs, base, ours)
        assertNotNull(merged2)
        assertFalse(merged2!!.text.contains("extra"))
    }

    private class TestNode(
        val dir: File,
        val identity: UserIdentity,
        val syncStore: SyncStore,
        val peers: PeerRegistry,
        val server: MeshServer,
        val api: MeshApi,
        val sync: MeshSync,
    ) {
        val nodeId: String = MeshCrypto.nodeId(identity.sshPublicKey)
        var group: MeshGroup? = null
    }
}
