package org.jetbrains.ifed.driver.api

import io.temporal.common.SearchAttributeKey

class Queues {
    companion object {
        const val DRIVER_TASKS = "driver-task-queue"
    }
}

class SearchAttrs {
    companion object {
        val ITERATION_ASSIGNABLE: SearchAttributeKey<Boolean> = SearchAttributeKey.forBoolean("assignable")
    }
}