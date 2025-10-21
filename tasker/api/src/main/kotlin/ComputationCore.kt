package org.jetbrains.ifed.tasker.api.service

import org.jetbrains.ifed.tasker.api.proto.Task
import org.jetbrains.ifed.tasker.api.proto.TaskStatus

interface ComputationCore {
    fun createTask(spec: Task): String
    fun find(taskId: String): ComputationTask?
}

interface ComputationTask {
    val taskId: String
    fun status(): TaskStatus
    fun cancel()
}