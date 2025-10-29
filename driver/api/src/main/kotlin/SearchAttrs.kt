package org.jetbrains.ifed.driver.api

import io.temporal.common.SearchAttributeKey

class SearchAttrs {
    companion object {
        val ITERATION_ASSIGNABLE: SearchAttributeKey<Boolean> = SearchAttributeKey.forBoolean(
            Constants.SA_ITERATION_ASSIGNABLE
        )
    }
}