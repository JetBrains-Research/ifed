package org.jetbrains.ifed.driver.api.temporal

import io.temporal.common.SearchAttributeKey

class SearchAttrs {
  companion object {
    val POPULATION: SearchAttributeKey<String> = SearchAttributeKey.forKeyword(Constants.SA_POPULATION)
    val ASSIGNABLE: SearchAttributeKey<Boolean> = SearchAttributeKey.forBoolean(Constants.SA_ASSIGNABLE)
  }
}
