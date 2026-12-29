package io.github.kniv001.apkworkbench.core.project

import java.util.UUID

/** The source key identifies an adapter binding. It never grants access by itself. */
data class Project(
    val name: String,
    val sourceKey: String,
    val id: String = UUID.randomUUID().toString(),
    val lastRevision: String? = null,
)
