package com.meowmorize.core.domain.sync

/**
 * 局域网同步的合并规则。
 *
 * 刻意做成纯函数：合并是这件事里**唯一没法靠界面兜底**的部分，判错就会丢数据，
 * 所以它必须能被单测反复验证，而不是埋在数据库代码里靠人工试。
 *
 * 两条规则：
 * 1. **任务属性**：`updatedAt` 更新的版本赢。整条覆盖，不做字段级合并——
 *    否则会出现「标题来自 A、内容来自 B」这种没人能解释的状态。
 * 2. **记忆进度**：最近一次复习更晚的赢。同一时刻再比复习次数，
 *    保证「看起来一样新」时不会因为顺序不同而在两端选出不同结果。
 *
 * 不比较 dueAt：到期时间是复习的**结果**，用「谁最后复习过」判断才有意义。
 * 反过来用 dueAt 比，会让「越晚到期越优先」——那是错的语义。
 */
object SyncMergeRules {

    /** 对方的任务内容是否应当覆盖本机。严格大于，平手保留本机。 */
    fun remoteItemWins(localUpdatedAt: Long, remoteUpdatedAt: Long): Boolean =
        remoteUpdatedAt > localUpdatedAt

    /**
     * 对方的记忆进度是否应当覆盖本机。
     *
     * @param localLastReviewedAt 本机最后复习时间；从未复习为 null
     * @param remoteLastReviewedAt 对方最后复习时间；从未复习为 null
     * @param localReps / remoteReps 累计复习次数，用于「时间戳相同」时的决胜
     */
    fun remoteStateWins(
        localLastReviewedAt: Long?,
        localReps: Int,
        remoteLastReviewedAt: Long?,
        remoteReps: Int,
    ): Boolean {
        val localAt = localLastReviewedAt ?: 0L
        val remoteAt = remoteLastReviewedAt ?: 0L
        if (remoteAt != localAt) return remoteAt > localAt
        // 时间戳相同（例如两端同一秒各复习一次）：次数多的一方更能代表「已经推进过」
        return remoteReps > localReps
    }
}
