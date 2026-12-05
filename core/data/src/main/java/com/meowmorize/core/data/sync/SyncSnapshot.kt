package com.meowmorize.core.data.sync

import com.meowmorize.core.database.entity.ItemEntity
import com.meowmorize.core.database.entity.ReviewLogEntity
import com.meowmorize.core.database.entity.ReviewStateEntity
import com.meowmorize.core.database.entity.SubjectEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * 同步用的内存快照。
 *
 * 和 `.mmr` 备份刻意**分成两个 format**：备份是「存档」，同步是「两台设备对账」，
 * 语义不同（备份可带可不带进度、导入可合并或跳过），混用同一个版本号会互相牵连。
 * 字段命名保持一致，便于人工排查。
 */
internal data class SyncSnapshot(
    val subjects: List<SyncSubjectRecord>,
    val items: List<SyncItemRecord>,
    /** 复习日志：历史明细，按「任务 + 时间 + 评分」去重后合并。 */
    val logs: List<SyncLogRecord>,
)

internal data class SyncSubjectRecord(
    val name: String,
    val colorArgb: Int,
    val sortOrder: Int,
    val weight: Double,
    val examAt: Long?,
)

internal data class SyncItemRecord(
    val topic: String,
    val content: String,
    val answer: String?,
    val source: String?,
    val contentFormat: String,
    val priority: String,
    val status: String,
    val estimatedMinutes: Int,
    val durationIsCustom: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val hint: String?,
    val deadlineAt: Long?,
    val subjectName: String?,
    val state: SyncStateRecord?,
)

internal data class SyncLogRecord(
    val subjectName: String?,
    val topic: String,
    val reviewedAt: Long,
    val grade: String,
    val intervalBefore: Int,
    val intervalAfter: Int,
    val stabilityAfter: Double,
    val stabilityBefore: Double,
    val difficultyBefore: Double,
    val difficultyAfter: Double,
    val phaseAfter: String,
    val elapsedDays: Double,
    val scheduledDueAt: Long?,
    val retrievability: Double,
    val itemRevision: Int,
    val hintUsed: Boolean,
    val wasOverdue: Boolean,
    val actualMs: Long,
)

internal data class SyncStateRecord(
    val dueAt: Long,
    val stability: Double,
    val difficulty: Double,
    val reps: Int,
    val lapses: Int,
    val phase: String,
    val scheduledDays: Int,
    val leech: Boolean,
    val lastReviewedAt: Long?,
    val leechSince: Long?,
    val learningStep: Int,
    val sameDayReps: Int,
)

internal object SyncSnapshotCodec {

    const val FORMAT = "meowmorize.sync"

    /** 协议与快照格式共用这个版本号；读到更高版本直接拒绝，不猜。 */
    const val VERSION = 1

    fun encode(
        deviceName: String,
        subjects: List<SubjectEntity>,
        items: List<ItemEntity>,
        states: Map<Long, ReviewStateEntity>,
        logs: List<ReviewLogEntity> = emptyList(),
    ): String {
        val subjectNames = subjects.associate { it.id to it.name }
        val keys = items.associate { it.id to (subjectNames[it.subjectId] to it.topic) }
        val root = JSONObject().apply {
            put("format", FORMAT)
            put("version", VERSION)
            put("device", deviceName)
            put("sentAt", System.currentTimeMillis())
            put("subjects", JSONArray().apply {
                subjects.forEach { subject ->
                    put(
                        JSONObject().apply {
                            put("name", subject.name)
                            put("colorArgb", subject.colorArgb)
                            put("sortOrder", subject.sortOrder)
                            put("weight", subject.weight)
                            subject.examAt?.let { put("examAt", it) }
                        },
                    )
                }
            })
            put("items", JSONArray().apply {
                items.forEach { item ->
                    put(
                        JSONObject().apply {
                            put("topic", item.topic)
                            put("content", item.content)
                            item.clozeAnswer?.let { put("answer", it) }
                            item.source?.let { put("source", it) }
                            put("contentFormat", item.contentFormat)
                            put("priority", item.priority)
                            put("status", item.status)
                            put("estimatedMinutes", item.estimatedMinutes)
                            put("durationIsCustom", item.durationIsCustom)
                            put("createdAt", item.createdAt)
                            put("updatedAt", item.updatedAt)
                            item.hint?.let { put("hint", it) }
                            item.deadlineAt?.let { put("deadlineAt", it) }
                            subjectNames[item.subjectId]?.let { put("subjectName", it) }
                            states[item.id]?.let { put("state", it.toJson()) }
                        },
                    )
                }
            })
            put("logs", JSONArray().apply {
                logs.forEach { log ->
                    // 任务已被删除的日志没有意义，也不该在对方那里复活一条孤儿记录
                    val key = keys[log.itemId] ?: return@forEach
                    put(
                        JSONObject().apply {
                            key.first?.let { put("subjectName", it) }
                            put("topic", key.second)
                            put("reviewedAt", log.reviewedAt)
                            put("grade", log.grade)
                            put("intervalBefore", log.intervalBefore)
                            put("intervalAfter", log.intervalAfter)
                            put("stabilityAfter", log.stabilityAfter)
                            put("stabilityBefore", log.stabilityBefore)
                            put("difficultyBefore", log.difficultyBefore)
                            put("difficultyAfter", log.difficultyAfter)
                            put("phaseAfter", log.phaseAfter)
                            put("elapsedDays", log.elapsedDays)
                            log.scheduledDueAt?.let { put("scheduledDueAt", it) }
                            put("retrievability", log.retrievability)
                            put("itemRevision", log.itemRevision)
                            put("hintUsed", log.hintUsed)
                            put("wasOverdue", log.wasOverdue)
                            put("actualMs", log.actualMs)
                        },
                    )
                }
            })
        }
        return root.toString()
    }

    fun decode(text: String): SyncSnapshot {
        val root = runCatching { JSONObject(text) }
            .getOrElse { throw IOException("对方发来的数据不是有效的同步包") }

        if (root.optString("format") != FORMAT) {
            throw IOException("对方使用的数据格式不匹配，请确认两端都是 Meowmorize")
        }
        val version = root.optInt("version", 1)
        if (version > VERSION) {
            throw IOException("对方版本更新（同步协议 v$version），请先升级本机应用")
        }

        val subjects = buildList {
            root.optJSONArray("subjects")?.let { array ->
                for (index in 0 until array.length()) {
                    val json = array.optJSONObject(index) ?: continue
                    val name = json.optString("name").trim()
                    if (name.isEmpty()) continue
                    add(
                        SyncSubjectRecord(
                            name = name,
                            colorArgb = json.optInt("colorArgb", DEFAULT_SUBJECT_COLOR),
                            sortOrder = json.optInt("sortOrder", 0),
                            weight = json.optDouble("weight", 1.0),
                            examAt = json.optLong("examAt", 0L).takeIf { it > 0L },
                        ),
                    )
                }
            }
        }

        val items = buildList {
            root.optJSONArray("items")?.let { array ->
                for (index in 0 until array.length()) {
                    val json = array.optJSONObject(index) ?: continue
                    val topic = json.optString("topic").trim()
                    val content = json.optString("content")
                    // 主题或内容为空的行直接丢弃：它们进不了任务库，也不该覆盖本机已有数据
                    if (topic.isEmpty() || content.isBlank()) continue
                    add(
                        SyncItemRecord(
                            topic = topic,
                            content = content,
                            answer = json.optString("answer").takeIf { it.isNotBlank() },
                            source = json.optString("source").takeIf { it.isNotBlank() },
                            contentFormat = json.optString("contentFormat", "PLAIN"),
                            priority = json.optString("priority", "NORMAL"),
                            status = json.optString("status", "ACTIVE"),
                            estimatedMinutes = json.optInt("estimatedMinutes", 5),
                            durationIsCustom = json.optBoolean("durationIsCustom", false),
                            createdAt = json.optLong("createdAt", 0L),
                            updatedAt = json.optLong("updatedAt", 0L),
                            hint = json.optString("hint").takeIf { it.isNotBlank() },
                            deadlineAt = json.optLong("deadlineAt", 0L).takeIf { it > 0L },
                            subjectName = json.optString("subjectName").takeIf { it.isNotBlank() },
                            state = json.optJSONObject("state")?.toStateRecord(),
                        ),
                    )
                }
            }
        }
        val logs = buildList {
            root.optJSONArray("logs")?.let { array ->
                for (index in 0 until array.length()) {
                    val json = array.optJSONObject(index) ?: continue
                    val topic = json.optString("topic").trim()
                    val reviewedAt = json.optLong("reviewedAt", 0L)
                    if (topic.isEmpty() || reviewedAt <= 0L) continue
                    add(
                        SyncLogRecord(
                            subjectName = json.optString("subjectName").takeIf { it.isNotBlank() },
                            topic = topic,
                            reviewedAt = reviewedAt,
                            grade = json.optString("grade", "GOOD"),
                            intervalBefore = json.optInt("intervalBefore", 0),
                            intervalAfter = json.optInt("intervalAfter", 0),
                            stabilityAfter = json.optDouble("stabilityAfter", 0.0),
                            stabilityBefore = json.optDouble("stabilityBefore", 0.0),
                            difficultyBefore = json.optDouble("difficultyBefore", 0.0),
                            difficultyAfter = json.optDouble("difficultyAfter", 0.0),
                            phaseAfter = json.optString("phaseAfter", "REVIEW"),
                            elapsedDays = json.optDouble("elapsedDays", 0.0),
                            scheduledDueAt = json.optLong("scheduledDueAt", 0L).takeIf { it > 0L },
                            retrievability = json.optDouble("retrievability", 0.0),
                            itemRevision = json.optInt("itemRevision", 1),
                            hintUsed = json.optBoolean("hintUsed", false),
                            wasOverdue = json.optBoolean("wasOverdue", false),
                            actualMs = json.optLong("actualMs", -1L),
                        ),
                    )
                }
            }
        }
        return SyncSnapshot(subjects = subjects, items = items, logs = logs)
    }

    // ---------- JSON 互转 ----------

    private fun ReviewStateEntity.toJson(): JSONObject = JSONObject().apply {
        put("dueAt", dueAt)
        put("stability", stability)
        put("difficulty", difficulty)
        put("reps", reps)
        put("lapses", lapses)
        put("phase", phase)
        put("scheduledDays", scheduledDays)
        put("leech", leech)
        lastReviewedAt?.let { put("lastReviewedAt", it) }
        leechSince?.let { put("leechSince", it) }
        put("learningStep", learningStep)
        put("sameDayReps", sameDayReps)
    }

    private fun JSONObject.toStateRecord(): SyncStateRecord = SyncStateRecord(
        dueAt = optLong("dueAt", 0L),
        stability = optDouble("stability", 1.0),
        difficulty = optDouble("difficulty", 5.0),
        reps = optInt("reps", 0),
        lapses = optInt("lapses", 0),
        phase = optString("phase", "NEW"),
        scheduledDays = optInt("scheduledDays", 0),
        leech = optBoolean("leech", false),
        lastReviewedAt = optLong("lastReviewedAt", 0L).takeIf { it > 0L },
        leechSince = optLong("leechSince", 0L).takeIf { it > 0L },
        learningStep = optInt("learningStep", 0),
        sameDayReps = optInt("sameDayReps", 0),
    )

    private const val DEFAULT_SUBJECT_COLOR = 0xFFF97316.toInt()
}
