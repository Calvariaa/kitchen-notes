package io.github.Calvariaa.kitchennotes.sync

import kotlinx.coroutines.sync.Mutex

/**
 * 本地仓库文件（`repo/dishes`、`repo/menus`、`sync_base/`）写入与读取合并的全局互斥锁。
 *
 * **铁律**：绝不在持有 `SyncLock.mutex` 时发起任何出站网络请求，
 * 否则两台设备同时互相同步时会触发分布式 A↔B 死锁。
 */
internal object SyncLock {
    val mutex = Mutex()
}
