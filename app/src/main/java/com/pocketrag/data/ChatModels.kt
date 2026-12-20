package com.pocketrag.data

enum class ChatRole { USER, ASSISTANT }

data class ChatMessage(
    val role: ChatRole,
    val text: String,
    val sources: List<String> = emptyList()
)

data class ChatSession(
    val id: Long,
    val title: String,
    val docNames: List<String>,
    val updatedAt: Long,
    val messageCount: Int = 0
)
