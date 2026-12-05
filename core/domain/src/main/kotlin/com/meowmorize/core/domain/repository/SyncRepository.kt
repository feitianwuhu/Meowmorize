package com.meowmorize.core.domain.repository

/** 局域网里发现到的一台设备。 */
data class SyncPeer(
    val name: String,
    val host: String,
    val port: Int,
)

/** 一次同步的合并结果。两端各自统计「自己被改了多少」。 */
data class SyncSummary(
    /** 对方有、本机没有的任务，已新建。 */
    val addedItems: Int = 0,
    /** 同一任务对方版本更新，已用对方覆盖内容。 */
    val updatedItems: Int = 0,
    /** 新建的学科。 */
    val addedSubjects: Int = 0,
    /** 记忆进度被对方更新（复习时间更晚）的条数。 */
    val updatedStates: Int = 0,
    /** 新增的复习日志条数（去重后）。 */
    val addedLogs: Int = 0,
    /** 对方发来的任务总数，用来让用户确认「确实收到东西了」。 */
    val remoteItems: Int = 0,
    val remoteSubjects: Int = 0,
) {
    val changed: Boolean
        get() = addedItems + updatedItems + addedSubjects + updatedStates + addedLogs > 0

    fun describe(): String = if (!changed) {
        "两端已经一致，没有需要同步的改动"
    } else {
        buildString {
            append("新增 $addedItems 条任务")
            if (addedSubjects > 0) append("、$addedSubjects 个学科")
            if (updatedItems > 0) append("、更新 $updatedItems 条内容")
            if (updatedStates > 0) append("、$updatedStates 条记忆进度")
            if (addedLogs > 0) append("、$addedLogs 条复习记录")
        }
    }
}

/** 同步过程的进度。界面直接照着这些状态显示，不自己猜。 */
sealed interface SyncProgress {
    /** 主机：服务已就绪，等对方连进来。 */
    data object WaitingForPeer : SyncProgress

    /** 已建立连接（PIN 校验通过）。 */
    data class Connected(val peerName: String) : SyncProgress

    /** 传输中，percent 为 0..1。 */
    data class Transferring(val percent: Float) : SyncProgress

    /** 正在写入本地数据库。 */
    data object Applying : SyncProgress
}

/**
 * 局域网同步。
 *
 * 设计目标：**没有云服务器也能让两台设备的数据合到一起**。
 *
 * - 传输只发生在同一局域网内，数据不经过任何第三方；
 * - 两端交换完整快照后**双向合并**：任务属性按 `updatedAt` 取新，
 *   记忆进度按「最近复习时间」取新，合并完成后两端内容一致；
 * - 不做字段级 diff：一条任务要么整体取新版本，要么整体不动，
 *   避免出现「标题来自 A、内容来自 B」这种没人能解释的状态。
 *
 * 已知边界（v1）：
 * - **删除不同步**：一端删掉的任务，另一端仍然保留，下次同步会把它带回来。
 *   没有墓碑表就做不到「删除也同步」，这是刻意的取舍（见 docs/LAN-SYNC.md）。
 * - 依赖两端系统时间大致准确：时间戳就是合并依据，差太多会让「谁更新」判错。
 */
interface SyncRepository {

    /** UDP 广播发现局域网内正在等待的主机；超时后返回已发现的结果。 */
    suspend fun discover(timeoutMillis: Long = 4000): List<SyncPeer>

    /** 本机在局域网里的 IPv4 地址，用于「手动输入 IP」时告诉用户该填什么。 */
    suspend fun localAddressHint(): String?

    /**
     * 作为主机等待一台设备连入并完成合并。
     *
     * 流程：等连接 → 校验 PIN → 发本方快照 → 收对方快照并合并 → 回发合并后的快照。
     * 之所以最后要回发：对方拿到的才是「两边的并集」，否则只完成了一半同步。
     */
    suspend fun host(
        pin: String,
        onProgress: (SyncProgress) -> Unit,
    ): SyncSummary

    /** 作为客户端连接主机并完成合并。 */
    suspend fun join(
        peer: SyncPeer,
        pin: String,
        onProgress: (SyncProgress) -> Unit,
    ): SyncSummary
}

/** 同步链路里固定下来的参数。手动指定 IP 时无法从发现报文拿到端口，所以必须一致。 */
object SyncDefaults {
    const val TCP_PORT = 47826
}
