package com.meowmorize.core.domain.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 合并规则的回归测试。
 *
 * 这几条断言对应的是「判错就丢数据」的路径：宁可多写几条测试，
 * 也不要靠两台真机手工试出来。
 */
class SyncMergeRulesTest {

    // ---------- 任务属性：按 updatedAt ----------

    @Test
    fun `对方的任务更新更晚时取对方`() {
        assertTrue(SyncMergeRules.remoteItemWins(localUpdatedAt = 100, remoteUpdatedAt = 200))
    }

    @Test
    fun `本机更新更晚时保留本机`() {
        assertFalse(SyncMergeRules.remoteItemWins(localUpdatedAt = 300, remoteUpdatedAt = 200))
    }

    @Test
    fun `时间戳相同保留本机，避免两端来回覆盖`() {
        assertFalse(SyncMergeRules.remoteItemWins(localUpdatedAt = 500, remoteUpdatedAt = 500))
    }

    // ---------- 记忆进度：按最近复习时间 ----------

    @Test
    fun `对方复习时间更晚时取对方进度`() {
        assertTrue(
            SyncMergeRules.remoteStateWins(
                localLastReviewedAt = 1_000,
                localReps = 5,
                remoteLastReviewedAt = 2_000,
                remoteReps = 1,
            ),
        )
    }

    @Test
    fun `本机复习更晚时保留本机进度`() {
        assertFalse(
            SyncMergeRules.remoteStateWins(
                localLastReviewedAt = 3_000,
                localReps = 2,
                remoteLastReviewedAt = 2_000,
                remoteReps = 9,
            ),
        )
    }

    @Test
    fun `复习时间相同则复习次数多的赢`() {
        assertTrue(
            SyncMergeRules.remoteStateWins(
                localLastReviewedAt = 2_000,
                localReps = 3,
                remoteLastReviewedAt = 2_000,
                remoteReps = 4,
            ),
        )
        assertFalse(
            SyncMergeRules.remoteStateWins(
                localLastReviewedAt = 2_000,
                localReps = 4,
                remoteLastReviewedAt = 2_000,
                remoteReps = 3,
            ),
        )
    }

    @Test
    fun `两端都没复习过时不覆盖`() {
        assertFalse(
            SyncMergeRules.remoteStateWins(
                localLastReviewedAt = null,
                localReps = 0,
                remoteLastReviewedAt = null,
                remoteReps = 0,
            ),
        )
    }

    @Test
    fun `对方从未复习不能覆盖本机已复习的进度`() {
        // 这是最容易写错的一条：null 若按 0 参与比较，会算出 remote < local（对），
        // 但若实现成「remote 有 state 就覆盖」，本机几周的复习进度会被清零
        assertFalse(
            SyncMergeRules.remoteStateWins(
                localLastReviewedAt = 5_000,
                localReps = 12,
                remoteLastReviewedAt = null,
                remoteReps = 0,
            ),
        )
    }

    @Test
    fun `本机未复习时接受对方任何已复习的进度`() {
        assertTrue(
            SyncMergeRules.remoteStateWins(
                localLastReviewedAt = null,
                localReps = 0,
                remoteLastReviewedAt = 1,
                remoteReps = 1,
            ),
        )
    }
}
