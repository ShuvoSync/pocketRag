package com.pocketrag.data

/** A document that has been parsed and cached in the local FTS index. */
data class DocRef(
    val name: String,
    val uri: String?,
    val chunkCount: Int,
    val addedAt: Long
)
