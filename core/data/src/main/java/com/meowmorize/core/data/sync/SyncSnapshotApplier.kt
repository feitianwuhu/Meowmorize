package com.meowmorize.core.data.sync

import androidx.room.withTransaction
import com.meowmorize.core.database.MeowmorizeDatabase
import com.meowmorize.core.database.dao.ItemDao
import com.meowmorize.core.database.dao.ReviewLogDao
import com.meowmorize.core.database.dao.ReviewStateDao
import com.meowmorize.core.database.dao.SubjectDao
import com.meowmorize.core.database.entity.ItemEntity
import com.meowmorize.core.database.entity.ReviewLogEntity
import com.meowmorize.core.database.entity.ReviewStateEntity
import com.meowmorize.core.database.entity.SubjectEntity
import com.meowmorize.core.domain.repository.SyncSummary
import com.meowmorize.core.domain.sync.SyncMergeRules
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把对方快照合并进本地库，以及把本地库读成快照。
 *
 * 所有写入放在一个事务里：同步中途失败时宁可整体不生效，也不要留下「一半任务是对方的、
 * 一半还是自己的」这种状态——那种状态没有办法判断到底哪边对。
 */
@Singleton
class SyncSnapshotApplier @Inject constructor(
    private val database: MeowmorizeDatabase,
    private val subjectDao: SubjectDao,
    private val itemDao: ItemDao,
    private val reviewStateDao: ReviewStateDao,
    private val reviewLogDao: ReviewLogDao,
) {

    /** 读当前库，编码成待发送的快照。 */
    suspend fun snapshotJson(deviceName: String): String {
        val subjects = subjectDao.getAll()
        val items = itemDao.observeAll().first()
        val states = reviewStateDao.getAll().associateBy { it.itemId }
        val logs = reviewLogDao.getAll()
        return SyncSnapshotCodec.encode(deviceName, subjects, items, states, logs)
    }

    /**
     * 合并对方快照。
     *
     * 匹配键与 `.mmr` 一致：`学科名 + 主题`。两端主键不同，只有这个组合在两台设备上
     * 表达同一件事；用 id 匹配在跨设备场景里必然错位。
     */
    internal suspend fun apply(snapshot: SyncSnapshot, now: Long = System.currentTimeMillis()): SyncSummary =
        database.withTransaction {
            var addedSubjects = 0
            val nameToId = subjectDao.getAll().associate { it.name to it.id }.toMutableMap()
            snapshot.subjects.forEach { record ->
                if (record.name in nameToId) return@forEach
                val id = subjectDao.insert(
                    SubjectEntity(
                        name = record.name,
                        colorArgb = record.colorArgb,
                        sortOrder = record.sortOrder,
                        createdAt = now,
                        weight = record.weight,
                        examAt = record.examAt,
                    ),
                )
                nameToId[record.name] = id
                addedSubjects++
            }

            val byKey = HashMap<String, ItemEntity>()
            itemDao.observeAll().first().forEach { byKey[keyOf(it.subjectId, it.topic)] = it }
            val localStates = reviewStateDao.getAll().associateBy { it.itemId }

            var addedItems = 0
            var updatedItems = 0
            var updatedStates = 0

            snapshot.items.forEach { remote ->
                val subjectId = remote.subjectName?.let { nameToId[it] }
                val key = keyOf(subjectId, remote.topic)
                val local = byKey[key]

                if (local == null) {
                    val entity = remote.toEntity(subjectId, now)
                    val id = itemDao.insert(entity)
                    // 同一份快照里若出现重复键（不该有，但不值得赌），第二次按「已存在」处理
                    byKey[key] = entity.copy(id = id)
                    addedItems++
                    remote.state?.let { reviewStateDao.upsert(it.toEntity(id, now)) }
                } else {
                    if (SyncMergeRules.remoteItemWins(local.updatedAt, remote.updatedAt)) {
                        val incoming = remote.toEntity(subjectId, now)
                        itemDao.update(
                            incoming.copy(
                                id = local.id,
                                revision = local.revision + 1,
                                // 创建时间取更早的那个：这条任务最早出现在哪台设备上，是事实
                                createdAt = if (local.createdAt in 1..now) {
                                    minOf(local.createdAt, incoming.createdAt)
                                } else {
                                    incoming.createdAt
                                },
                                updatedAt = maxOf(local.updatedAt, incoming.updatedAt),
                            ),
                        )
                        updatedItems++
                    }

                    val localState = localStates[local.id]
                    if (remote.state != null && (
                            localState == null ||
                                SyncMergeRules.remoteStateWins(
                                    localLastReviewedAt = localState.lastReviewedAt,
                                    localReps = localState.reps,
                                    remoteLastReviewedAt = remote.state.lastReviewedAt,
                                    remoteReps = remote.state.reps,
                                )
                            )
                    ) {
                        reviewStateDao.upsert(remote.state.toEntity(local.id, now))
                        updatedStates++
                    }
                }
            }

            // 复习日志按「学科名 + 主题 + 时间 + 评分」去重后并集。
            // 用名称而不是 id 拼键：两端主键不同，用 id 去重会全部漏判、把历史翻倍。
            val subjectNameById = nameToId.entries.associate { (name, id) -> id to name }
            val itemsById = byKey.values.associateBy { it.id }
            val existingLogKeys = HashSet<String>()
            reviewLogDao.getAll().forEach { log ->
                val item = itemsById[log.itemId] ?: return@forEach
                existingLogKeys += logKey(subjectNameById[item.subjectId], item.topic, log.reviewedAt, log.grade)
            }

            var addedLogs = 0
            snapshot.logs.forEach { remote ->
                val subjectId = remote.subjectName?.let { nameToId[it] }
                val item = byKey[keyOf(subjectId, remote.topic)] ?: return@forEach
                val key = logKey(remote.subjectName, remote.topic, remote.reviewedAt, remote.grade)
                // 同一份快照里也可能重复，插入后要立刻登记
                if (!existingLogKeys.add(key)) return@forEach
                reviewLogDao.insert(
                    ReviewLogEntity(
                        itemId = item.id,
                        reviewedAt = remote.reviewedAt,
                        grade = remote.grade,
                        intervalBefore = remote.intervalBefore,
                        intervalAfter = remote.intervalAfter,
                        stabilityAfter = remote.stabilityAfter,
                        phaseAfter = remote.phaseAfter,
                        itemRevision = remote.itemRevision,
                        elapsedDays = remote.elapsedDays,
                        scheduledDueAt = remote.scheduledDueAt,
                        stabilityBefore = remote.stabilityBefore,
                        difficultyBefore = remote.difficultyBefore,
                        difficultyAfter = remote.difficultyAfter,
                        retrievability = remote.retrievability,
                        hintUsed = remote.hintUsed,
                        wasOverdue = remote.wasOverdue,
                        actualMs = remote.actualMs,
                    ),
                )
                addedLogs++
            }

            SyncSummary(
                addedItems = addedItems,
                updatedItems = updatedItems,
                addedSubjects = addedSubjects,
                updatedStates = updatedStates,
                addedLogs = addedLogs,
                remoteItems = snapshot.items.size,
                remoteSubjects = snapshot.subjects.size,
            )
        }

    private fun keyOf(subjectId: Long?, topic: String): String = "${subjectId ?: -1}|$topic"

    private fun logKey(subjectName: String?, topic: String, reviewedAt: Long, grade: String): String =
        "${subjectName.orEmpty()}|$topic|$reviewedAt|$grade"

    private fun SyncItemRecord.toEntity(subjectId: Long?, now: Long): ItemEntity = ItemEntity(
        subjectId = subjectId,
        topic = topic,
        content = content,
        source = source,
        priority = priority,
        status = status,
        estimatedMinutes = estimatedMinutes.coerceIn(1, 240),
        createdAt = createdAt.takeIf { it > 0L } ?: now,
        updatedAt = updatedAt.takeIf { it > 0L } ?: now,
        durationIsCustom = durationIsCustom,
        hint = hint,
        contentFormat = contentFormat,
        deadlineAt = deadlineAt,
        clozeAnswer = answer,
    )

    private fun SyncStateRecord.toEntity(itemId: Long, now: Long): ReviewStateEntity = ReviewStateEntity(
        itemId = itemId,
        // 缺失或异常值一律回落到「现在就该复习」：宁可早复习，也不要出一个永不到期的幽灵状态
        dueAt = dueAt.takeIf { it > 0L } ?: now,
        stability = stability.coerceAtLeast(0.1),
        difficulty = difficulty.coerceIn(1.0, 10.0),
        reps = reps.coerceAtLeast(0),
        lapses = lapses.coerceAtLeast(0),
        phase = phase,
        lastReviewedAt = lastReviewedAt,
        scheduledDays = scheduledDays.coerceAtLeast(0),
        leech = leech,
        leechSince = leechSince,
        learningStep = learningStep,
        sameDayReps = sameDayReps,
    )
}
