package org.jetbrains.ifed.common.server

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

private suspend fun RoutingContext.validate(field: String, message: String, validator: () -> Boolean): Unit? {
  if (!validator()) {
    val text = "Request field '$field', validation failed: $message"
    call.application.log.warn(text)
    call.respondText(
      text = text,
      status = HttpStatusCode.BadRequest
    )
    return null
  }

  return Unit
}

suspend fun <T : Comparable<T>> RoutingContext.validateGt(field: String, lhs: T, rhs: T) =
  validate(field, "$lhs > $rhs") { lhs > rhs }

suspend fun <T : Comparable<T>> RoutingContext.validateGe(field: String, lhs: T, rhs: T) =
  validate(field, "$lhs >= $rhs") { lhs >= rhs }

suspend fun <T : Comparable<T>> RoutingContext.validateLe(field: String, lhs: T, rhs: T) =
  validate(field, "$lhs <= $rhs") { lhs <= rhs }

suspend fun <T> RoutingContext.validateNe(field: String, lhs: T, rhs: T) =
  validate(field, "'$lhs' != '$rhs'") { lhs != rhs }

suspend fun RoutingContext.validateMatches(field: String, value: String, regex: Regex) =
  validate(field, "matches ${regex.pattern}") { regex.matches(value) }

suspend fun RoutingContext.notFound(message: String) {
  call.respond(HttpStatusCode.NotFound, message)
}
