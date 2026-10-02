#pragma once

#include <stdexcept>
#include <string>
namespace at { class Tensor; }

namespace ifed_failure {
inline thread_local void (*capture_location)() = nullptr;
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
  if (capture_location) { try { capture_location(); } catch (...) {} }
  throw std::runtime_error(message);
}
void reset_context(const char* config_path);
void record_location(const std::string& token);
void model_tensor(const char* kind, const std::string& name, const at::Tensor& tensor);
bool public_field(const char* kind, const std::string& name);
void source_tensor(const std::string& name, const at::Tensor& tensor);
const char* context_json();
}

#define IFED_CHECK(condition, code, message) \
  do { if (!(condition)) ifed_failure::fail(code, message); } while (false)
