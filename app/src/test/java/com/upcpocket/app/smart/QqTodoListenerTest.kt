package com.upcpocket.app.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QqTodoListenerTest {
    @Test
    fun ordinaryGroupChatCreatesOnlyAReplyLabelAndFiltersSystemAlerts() {
        val first = requireNotNull(qqChatAction(true, "小组", "普通群聊文本", "chat-1", 10))
        val next = requireNotNull(qqChatAction(true, "小组", "另一条文本", "chat-1", 11))
        assertEquals("回复 小组", first.todo.title)
        assertEquals(first.chat, next.chat)
        assertNotEquals(first.todo.externalId, next.todo.externalId)
        assertNull(qqChatAction(true, "系统通知", "通知", "system", 20))
        assertNull(qqChatAction(false, "推广", "优惠", null, 21))
        assertNull(qqChatAction(true, "QQ", "你收到了一条新消息", null, 22))
    }
}
