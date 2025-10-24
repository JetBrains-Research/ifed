package org.jetbrains.ifed.tasker.api.service

import org.jetbrains.ifed.tasker.api.proto.ComputationTask
import org.jetbrains.ifed.tasker.api.proto.ComputationTaskStatus

// todo: remove abstraction
interface ComputationCore {
    fun createTask(spec: ComputationTask): String
    fun findTask(taskId: String): ComputationTask?
}

interface ComputationTask {
    val taskId: String
    fun status(): ComputationTaskStatus
    fun cancel()
}