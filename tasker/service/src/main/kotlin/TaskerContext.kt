package org.jetbrains.ifed.tasker.service

data class TaskerContext(
    val port: Int = 0,
    val workflowServer: String,
    val workflowTaskQueue: String,
) {
    companion object
}