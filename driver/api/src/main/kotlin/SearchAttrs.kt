package org.jetbrains.ifed.driver.api

import io.temporal.common.SearchAttributeKey

class SearchAttrs {
    companion object {
        val POPULATION: SearchAttributeKey<String> = SearchAttributeKey.forText(Constants.SA_POPULATION)
        val ASSIGNABLE: SearchAttributeKey<Boolean> = SearchAttributeKey.forBoolean(Constants.SA_ASSIGNABLE)
    }
}