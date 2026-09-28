#pragma once

#include <stdexcept>

namespace ifed_failure {
inline thread_local const char* reason = "UNKNOWN";
inline thread_local const char* stage = "UNKNOWN";
inline thread_local void (*observer)(const char*, void*) = nullptr;
inline thread_local void* observer_context = nullptr;

inline void report_stage(const char* value) {
  stage = value;
  if (observer) observer(value, observer_context);
}

[[noreturn]] inline void fail(const char* code, const char* message) {
  reason = code;
  throw std::runtime_error(message);
}
}

#define IFED_CHECK(condition, code, message) \
  do { if (!(condition)) ifed_failure::fail(code, message); } while (false)
