package com.upcpocket.app.todo

enum class TodoCategory(val label: String) {
    CLASS("上课"), HOMEWORK("作业"), EXAM("考试"), REPLY("回消息"),
}

enum class TodoSource { TIMETABLE, ZHIHUISHU, RECORDING, QQ }

data class SmartTodoItem(
    val externalId: String,
    val category: TodoCategory,
    val title: String,
    val dueAt: Long? = null,
)
