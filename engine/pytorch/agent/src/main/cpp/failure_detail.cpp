#include "failure_detail.h"
#include <fstream>
#include <set>
#include <nlohmann/json.hpp>
#include <torch/torch.h>
#include <torch/csrc/jit/runtime/interpreter.h>

namespace ifed_failure {
namespace {
thread_local nlohmann::json locations;
thread_local std::set<std::string> outputs;
thread_local std::set<std::pair<std::string, std::string>> model_fields;
thread_local nlohmann::json context;
thread_local std::string encoded;

void capture() {
  if (context.contains("location") && !context["location"].is_null()) return;
  const auto frames = torch::jit::currentCallstack();
  for (auto frame = frames.rbegin(); frame != frames.rend(); ++frame) {
    auto range = frame->range;
    if (auto original = range.findSourceRangeThatGenerated()) range = *original;
    if (!range.source() || !range.source()->filename()) continue;
    const auto line = range.source()->lineno_to_source_lineno(range.source()->lineno_for_offset(range.start()));
    const auto token = *range.source()->filename() + ":" + std::to_string(line);
    if (locations.contains(token)) { record_location(token); return; }
  }
}

const char* diagnostic_dtype(at::ScalarType type) {
  switch (type) {
    case at::kHalf: return "FLOAT16";
    case at::kBFloat16: return "BFLOAT16";
    case at::kFloat: return "FLOAT32";
    case at::kDouble: return "FLOAT64";
    case at::kComplexHalf: return "COMPLEX32";
    case at::kComplexFloat: return "COMPLEX64";
    case at::kComplexDouble: return "COMPLEX128";
    case at::kChar: return "INT8";
    case at::kShort: return "INT16";
    case at::kInt: return "INT32";
    case at::kLong: return "INT64";
    case at::kByte: return "UINT8";
    case at::kBool: return "BOOL";
    default: return "UNKNOWN";
  }
}
}

void reset_context(const char* config_path) {
  encoded.clear();
  context = nullptr;
  locations = nullptr;
  outputs.clear();
  model_fields.clear();
  capture_location = nullptr;
  locations = nlohmann::json::object();
  context = {{"location", nullptr}, {"fields", nlohmann::json::array()}};
  capture_location = capture;
  try {
    std::ifstream stream(config_path);
    auto config = nlohmann::json::parse(stream);
    for (const auto& field : config.value("deviceCompatibility", nlohmann::json::array())) {
      model_fields.emplace(field.at("kind").get<std::string>(), field.at("name").get<std::string>());
    }
    if (config.contains("diagnostics")) {
      const auto& metadata = config.at("diagnostics");
      if (metadata.contains("locations") && metadata["locations"].is_object()) locations = metadata["locations"];
      for (const auto& name : metadata.value("outputs", nlohmann::json::array())) {
        if (name.is_string()) outputs.insert(name.get<std::string>());
      }
    }
  } catch (...) { locations = nlohmann::json::object(); outputs.clear(); model_fields.clear(); }
}

void record_location(const std::string& token) {
  if (locations.contains(token)) context["location"] = locations[token];
}

static void tensor_field(const char* kind, const std::string& name, const at::Tensor& tensor) {
  if (!tensor.defined() || context["fields"].size() >= 8) return;
  const auto shape = tensor.dim() <= 16 ? nlohmann::json(tensor.sizes().vec()) : nlohmann::json(nullptr);
  context["fields"].push_back({
    {"field", {{"kind", kind}, {"dataset", nullptr}, {"name", name}}},
    {"expected", nullptr}, {"actual", {{"dtype", diagnostic_dtype(tensor.scalar_type())}, {"shape", shape}}}
  });
}

bool public_field(const char* kind, const std::string& name) {
  return std::string(kind) == "SOURCE_OUTPUT" ? outputs.count(name) != 0 : model_fields.count({kind, name}) != 0;
}

void source_tensor(const std::string& name, const at::Tensor& tensor) {
  if (outputs.count(name)) tensor_field("SOURCE_OUTPUT", name, tensor);
}

void model_tensor(const char* kind, const std::string& name, const at::Tensor& tensor) {
  if (model_fields.count({kind, name})) tensor_field(kind, name, tensor);
}

const char* context_json() {
  try { encoded = context.dump(); }
  catch (...) { encoded.clear(); }
  return encoded.c_str();
}
}
