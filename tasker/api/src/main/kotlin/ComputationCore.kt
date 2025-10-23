package org.jetbrains.ifed.tasker.api.service

import org.jetbrains.ifed.tasker.api.proto.Task
import org.jetbrains.ifed.tasker.api.proto.TaskStatus

// todo: remove abstraction
interface ComputationCore {
    fun createTask(spec: Task): String
    fun findTask(taskId: String): ComputationTask?
}

interface ComputationTask {
    val taskId: String
    fun status(): TaskStatus
    fun cancel()
}