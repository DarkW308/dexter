package com.aistudio.dexter.data.repository

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.util.Log
import com.aistudio.dexter.data.db.DexterDatabaseHelper
import com.aistudio.dexter.data.model.Priority
import com.aistudio.dexter.data.model.TaskCounts
import com.aistudio.dexter.data.model.TaskItem
import com.aistudio.dexter.data.model.TaskStatus
import com.aistudio.dexter.engine.Needle3Engine

open class TaskRepository(dbHelper: DexterDatabaseHelper) : BaseRepository(dbHelper), TaskDataSource {

    constructor(context: Context) : this(DexterDatabaseHelper.getInstance(context))

    override fun getTaskById(taskId: Long): TaskItem? {
        val db = readableDb
        val cursor = db.rawQuery(
            "SELECT id, title, priority, project_id, status, due_at, scheduled_start, scheduled_end, estimated_duration_seconds, completion_source, created_at, notes, category FROM tasks WHERE id = ?",
            arrayOf(taskId.toString())
        )
        cursor.use {
            if (it.moveToFirst()) {
                return parseTaskCursor(it)
            }
        }
        return null
    }

    open override fun createTask(
        title: String,
        priority: Priority,
        projectId: Long?,
        dueAt: Long?,
        scheduledStart: Long?,
        scheduledEnd: Long?,
        durationSeconds: Long?,
        actorType: String,
        notes: String,
        category: String,
        requestId: String
    ): TaskItem {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("title", title.trim())
            put("priority", priority.name)
            if (projectId != null) put("project_id", projectId)
            put("status", "PENDING")
            if (dueAt != null && dueAt > 0) put("due_at", dueAt)
            if (scheduledStart != null && scheduledStart > 0) put("scheduled_start", scheduledStart)
            if (scheduledEnd != null && scheduledEnd > 0) put("scheduled_end", scheduledEnd)
            if (durationSeconds != null && durationSeconds > 0) put("estimated_duration_seconds", durationSeconds)
            put("created_at", now)
            put("notes", notes)
            put("category", category)
        }

        val id = dbHelper.insertWithIdempotencyAndUndo("tasks", 1, requestId, values)
        val finalId = if (id > 0) id else {
            getTaskByRequestId(requestId)?.id ?: 1L
        }

        if (id > 0) {
            val occValues = ContentValues().apply {
                put("task_id", finalId)
                put("status", "SCHEDULED")
                put("scheduled_start", scheduledStart ?: now)
                put("scheduled_end", scheduledEnd ?: (now + (durationSeconds ?: 1800) * 1000))
                put("created_at", now)
            }
            writableDb.insert("task_occurrences", null, occValues)
        }
        DexterRepository.notifyDataChanged()

        return TaskItem(
            id = finalId,
            title = title.trim(),
            priority = priority,
            projectId = projectId,
            status = TaskStatus.PENDING,
            dueAt = dueAt,
            dueTimestamp = dueAt,
            scheduledStart = scheduledStart,
            scheduledEnd = scheduledEnd,
            estimatedDurationSeconds = durationSeconds,
            durationSeconds = durationSeconds,
            notes = notes,
            category = category,
            createdAt = now
        )
    }

    fun getTaskByRequestId(requestId: String): TaskItem? {
        if (requestId.isBlank()) return null
        val db = readableDb
        val cursor = db.rawQuery(
            "SELECT id, title, priority, project_id, status, due_at, scheduled_start, scheduled_end, estimated_duration_seconds, completion_source, created_at, notes, category FROM tasks WHERE request_id = ? LIMIT 1",
            arrayOf(requestId)
        )
        cursor.use {
            if (it.moveToFirst()) return parseTaskCursor(it)
        }
        return null
    }

    fun createTask(
        title: String,
        priority: Priority,
        dueTimestamp: Long,
        notes: String,
        category: String,
        requestId: String = ""
    ): TaskItem {
        return createTask(
            title = title,
            priority = priority,
            projectId = null,
            dueAt = dueTimestamp,
            scheduledStart = null,
            scheduledEnd = null,
            durationSeconds = null,
            actorType = "USER",
            notes = notes,
            category = category,
            requestId = requestId
        )
    }

    override fun completeTask(
        taskId: Long,
        completionSource: String,
        actorType: String
    ): Boolean {
        val values = ContentValues().apply {
            put("status", "COMPLETED")
            put("completion_source", completionSource)
        }
        val rows = dbHelper.updateWhereWithUndo("tasks", 1, values, "id = ?", arrayOf(taskId.toString()))
        if (rows > 0) {
            val occValues = ContentValues().apply {
                put("status", "COMPLETED")
                put("completed_at", System.currentTimeMillis())
            }
            writableDb.update("task_occurrences", occValues, "task_id = ?", arrayOf(taskId.toString()))
            DexterRepository.notifyDataChanged()
        }
        return rows > 0
    }

    fun userReportTaskCompletion(taskId: Long): Boolean {
        return completeTask(taskId, completionSource = "USER_REPORTED", actorType = "USER")
    }

    fun cancelTask(taskId: Long, actorType: String = "USER"): Boolean {
        val values = ContentValues().apply {
            put("status", "CANCELLED")
        }
        val rows = dbHelper.updateWhereWithUndo("tasks", 1, values, "id = ?", arrayOf(taskId.toString()))
        if (rows > 0) {
            val occValues = ContentValues().apply {
                put("status", "CANCELLED")
            }
            writableDb.update("task_occurrences", occValues, "task_id = ?", arrayOf(taskId.toString()))
            DexterRepository.notifyDataChanged()
        }
        return rows > 0
    }

    fun completeAllTasks(actorType: String = "USER"): Int {
        val values = ContentValues().apply {
            put("status", "COMPLETED")
            put("completion_source", "DEXTER_RECORDED")
        }
        val count = dbHelper.updateWhereWithUndo("tasks", 1, values, "status = 'PENDING'", null)
        if (count > 0) {
            DexterRepository.notifyDataChanged()
        }
        return count
    }

    override fun markTaskPending(taskId: Long): Boolean {
        val values = ContentValues().apply {
            put("status", "PENDING")
            putNull("completion_source")
        }
        val rows = dbHelper.updateWhereWithUndo("tasks", 1, values, "id = ?", arrayOf(taskId.toString()))
        if (rows > 0) {
            val occValues = ContentValues().apply {
                put("status", "SCHEDULED")
                putNull("completed_at")
            }
            writableDb.update("task_occurrences", occValues, "task_id = ?", arrayOf(taskId.toString()))
            DexterRepository.notifyDataChanged()
        }
        return rows > 0
    }

    override fun toggleTaskCompletion(taskId: Long): Boolean {
        val task = getTaskById(taskId) ?: return false
        return if (task.status == TaskStatus.COMPLETED) {
            markTaskPending(taskId)
        } else {
            completeTask(taskId)
        }
    }

    override fun deleteTask(taskId: Long): Boolean {
        val db = writableDb
        db.beginTransaction()
        return try {
            val preImage = dbHelper.readRowById(db, "tasks", taskId)
            if (preImage != null) {
                dbHelper.recordUndoSnapshot(db, 1, "tasks", taskId, "DELETE", preImage)
            }
            db.delete("task_occurrences", "task_id = ?", arrayOf(taskId.toString()))
            val rows = db.delete("tasks", "id = ?", arrayOf(taskId.toString()))
            db.setTransactionSuccessful()
            if (rows > 0) {
                DexterRepository.notifyDataChanged()
            }
            rows > 0
        } finally {
            db.endTransaction()
        }
    }

    override fun searchTasks(query: String, limit: Int): List<TaskItem> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return listPendingTasks(limit)

        val sanitized = DexterDatabaseHelper.sanitizeFtsQuery(cleanQuery)
        val list = mutableListOf<TaskItem>()
        val db = readableDb

        // 1. SQLite FTS5 MATCH Query
        if (sanitized.isNotBlank()) {
            try {
                val sql = """
                    SELECT t.id, t.title, t.priority, t.project_id, t.status, t.due_at, t.scheduled_start, 
                           t.scheduled_end, t.estimated_duration_seconds, t.completion_source, t.created_at, t.notes, t.category
                    FROM tasks t
                    JOIN tasks_fts f ON t.id = f.rowid
                    WHERE tasks_fts MATCH ?
                    ORDER BY bm25(tasks_fts) ASC
                    LIMIT ?
                """.trimIndent()
                val cursor = db.rawQuery(sql, arrayOf(sanitized, limit.toString()))
                cursor.use {
                    while (it.moveToNext()) {
                        list.add(parseTaskCursor(it))
                    }
                }
            } catch (e: Exception) {
                Log.w("TaskRepository", "FTS5 task query notice: ${e.message}")
            }
        }

        // 2. Semantic vector embedding fallback if FTS5 returns 0 matches
        if (list.isEmpty()) {
            val allTasks = getAllTasks(limit = 100)
            if (allTasks.isNotEmpty()) {
                try {
                    val needleEngine = Needle3Engine.getInstance(dbHelper.context)
                    val queryVec = needleEngine.extractEmbedding(cleanQuery)
                    val ranked = allTasks.map { task ->
                        val docText = "${task.title} ${task.notes} ${task.category}".trim()
                        val taskVec = needleEngine.extractEmbedding(docText)
                        val sim = needleEngine.cosineSimilarity(queryVec, taskVec)
                        Pair(task, sim)
                    }.filter { it.second > 0.30f }
                     .sortedByDescending { it.second }
                     .take(limit)
                     .map { it.first }
                    list.addAll(ranked)
                } catch (e: Exception) {
                    Log.w("TaskRepository", "Semantic task embedding notice: ${e.message}")
                }
            }
        }

        return list
    }

    override fun getAllTasks(limit: Int): List<TaskItem> {
        val list = mutableListOf<TaskItem>()
        val db = readableDb
        val cursor = db.rawQuery(
            "SELECT id, title, priority, project_id, status, due_at, scheduled_start, scheduled_end, estimated_duration_seconds, completion_source, created_at, notes, category FROM tasks WHERE status != 'CANCELLED' ORDER BY CASE status WHEN 'PENDING' THEN 1 WHEN 'IN_PROGRESS' THEN 2 ELSE 3 END, CASE priority WHEN 'CRITICAL' THEN 1 WHEN 'HIGH' THEN 2 WHEN 'NORMAL' THEN 3 ELSE 4 END, id DESC LIMIT ?",
            arrayOf(limit.toString())
        )
        cursor.use {
            while (it.moveToNext()) {
                list.add(parseTaskCursor(it))
            }
        }
        return list
    }

    override fun listPendingTasks(limit: Int): List<TaskItem> {
        val list = mutableListOf<TaskItem>()
        val db = readableDb
        val cursor = db.rawQuery(
            "SELECT id, title, priority, project_id, status, due_at, scheduled_start, scheduled_end, estimated_duration_seconds, completion_source, created_at, notes, category FROM tasks WHERE status = 'PENDING' ORDER BY CASE priority WHEN 'CRITICAL' THEN 1 WHEN 'HIGH' THEN 2 WHEN 'NORMAL' THEN 3 ELSE 4 END, id DESC LIMIT ?",
            arrayOf(limit.toString())
        )
        cursor.use {
            while (it.moveToNext()) {
                list.add(parseTaskCursor(it))
            }
        }
        return list
    }

    override fun listCompletedTasks(limit: Int): List<TaskItem> {
        val list = mutableListOf<TaskItem>()
        val db = readableDb
        val cursor = db.rawQuery(
            "SELECT id, title, priority, project_id, status, due_at, scheduled_start, scheduled_end, estimated_duration_seconds, completion_source, created_at, notes, category FROM tasks WHERE status = 'COMPLETED' ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        )
        cursor.use {
            while (it.moveToNext()) {
                list.add(parseTaskCursor(it))
            }
        }
        return list
    }

    override fun getTaskCounts(): TaskCounts {
        val db = readableDb
        var pending = 0
        var completed = 0

        val cursor = db.rawQuery("SELECT status, COUNT(*) FROM tasks GROUP BY status", null)
        cursor.use {
            while (it.moveToNext()) {
                val status = it.getString(0) ?: ""
                val count = it.getInt(1)
                if (status == "PENDING") pending = count
                else if (status == "COMPLETED") completed = count
            }
        }
        return TaskCounts(pending = pending, completed = completed, total = pending + completed)
    }

    private fun parseTaskCursor(cursor: Cursor): TaskItem {
        return TaskItem(
            id = cursor.getLong(0),
            title = cursor.getString(1) ?: "",
            priority = Priority.fromString(cursor.getString(2) ?: "NORMAL"),
            projectId = if (cursor.isNull(3)) null else cursor.getLong(3),
            status = TaskStatus.fromString(cursor.getString(4) ?: "PENDING"),
            dueAt = if (cursor.isNull(5)) null else cursor.getLong(5),
            dueTimestamp = if (cursor.isNull(5)) null else cursor.getLong(5),
            scheduledStart = if (cursor.isNull(6)) null else cursor.getLong(6),
            scheduledEnd = if (cursor.isNull(7)) null else cursor.getLong(7),
            estimatedDurationSeconds = if (cursor.isNull(8)) null else cursor.getLong(8),
            durationSeconds = if (cursor.isNull(8)) null else cursor.getLong(8),
            completionSource = if (cursor.isNull(9)) null else cursor.getString(9),
            createdAt = cursor.getLong(10),
            notes = cursor.getString(11) ?: "",
            category = cursor.getString(12) ?: "General"
        )
    }
}
