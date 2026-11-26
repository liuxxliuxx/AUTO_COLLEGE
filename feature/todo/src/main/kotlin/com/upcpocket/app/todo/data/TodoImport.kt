package com.upcpocket.app.todo.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.Query

/** A missing task with an existing import key represents a user's deletion. */
@Entity(tableName = "todo_imports", primaryKeys = ["owner", "source", "scope", "externalId"],
    indices = [Index(value = ["taskId"], unique = true)])
data class TodoImport(
    val owner: String,
    val source: String,
    val scope: String,
    val externalId: String,
    val taskId: String,
)

@Dao
interface TodoImportDao {
    @Query("SELECT * FROM todo_imports WHERE owner = :owner AND source = :source AND scope = :scope")
    suspend fun forScope(owner: String, source: String, scope: String): List<TodoImport>

    @Query("SELECT * FROM todo_imports WHERE owner != ''")
    suspend fun schoolImports(): List<TodoImport>

    @Query("SELECT EXISTS(SELECT 1 FROM todo_imports WHERE taskId = :id)")
    suspend fun containsTask(id: String): Boolean

    @Insert suspend fun insert(row: TodoImport)

    @Query("DELETE FROM todo_imports WHERE taskId = :id")
    suspend fun delete(id: String)
}
