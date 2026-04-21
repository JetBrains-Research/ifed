#include "safetensors.h"
#include <fstream>
#include <nlohmann/json.hpp>
#include <stdexcept>
#include <vector>
#include <algorithm>

using json = nlohmann::json;

static constexpr size_t MAX_HEADER_SIZE = 100 * 1024 * 1024; // 100 MB

static torch::ScalarType dtype_from_string(const std::string& dtype) {
  if (dtype == "F32") return torch::kFloat32;
  if (dtype == "F64") return torch::kFloat64;
  if (dtype == "F16") return torch::kFloat16;
  if (dtype == "BF16") return torch::kBFloat16;
  if (dtype == "I8") return torch::kInt8;
  if (dtype == "I16") return torch::kInt16;
  if (dtype == "I32") return torch::kInt32;
  if (dtype == "I64") return torch::kInt64;
  if (dtype == "U8") return torch::kUInt8;
  if (dtype == "BOOL") return torch::kBool;
  throw std::runtime_error("Unsupported safetensors dtype: " + dtype);
}

static std::string dtype_to_string(const torch::ScalarType dtype) {
  switch (dtype) {
    case torch::kFloat32: return "F32";
    case torch::kFloat64: return "F64";
    case torch::kFloat16: return "F16";
    case torch::kBFloat16: return "BF16";
    case torch::kInt8: return "I8";
    case torch::kInt16: return "I16";
    case torch::kInt32: return "I32";
    case torch::kInt64: return "I64";
    case torch::kUInt8: return "U8";
    case torch::kBool: return "BOOL";
    default: throw std::runtime_error("Unsupported torch dtype for safetensors");
  }
}

std::unordered_map<std::string, torch::Tensor> load_safetensors(const std::string& path) {
  std::ifstream file(path, std::ios::binary);
  if (!file) throw std::runtime_error("Cannot open safetensors file: " + path);

  // Get file size
  file.seekg(0, std::ios::end);
  const size_t file_size = file.tellg();
  file.seekg(0);

  if (file_size < 8) throw std::runtime_error("Safetensors file too small: " + path);

  // Read header size (8 bytes, u64 LE)
  uint64_t header_size = 0;
  file.read(reinterpret_cast<char*>(&header_size), 8);
  if (!file) throw std::runtime_error("Failed to read safetensors header size");
  if (header_size > MAX_HEADER_SIZE) {
    throw std::runtime_error("Safetensors header too large: " + std::to_string(header_size));
  }
  if (8 + header_size > file_size) {
    throw std::runtime_error("Safetensors header size exceeds file size");
  }

  // Read JSON header
  std::string header_str(header_size, '\0');
  file.read(header_str.data(), static_cast<std::streamsize>(header_size));
  if (!file) throw std::runtime_error("Failed to read safetensors header");

  const auto header = json::parse(header_str);
  const size_t data_offset = 8 + header_size;
  const size_t data_size = file_size - data_offset;

  std::unordered_map<std::string, torch::Tensor> result;
  for (const auto& [name, info] : header.items()) {
    if (name == "__metadata__") continue;

    const auto dtype = dtype_from_string(info["dtype"].get<std::string>());
    const auto shape_vec = info["shape"].get<std::vector<int64_t>>();
    const auto offsets = info["data_offsets"].get<std::vector<size_t>>();
    if (offsets.size() != 2) {
      throw std::runtime_error("Tensor '" + name + "': data_offsets must have 2 elements");
    }

    const size_t start = offsets[0];
    const size_t end = offsets[1];

    // Validate offsets against data section bounds
    if (end < start) {
      throw std::runtime_error("Tensor '" + name + "': end offset < start offset");
    }
    if (end > data_size) {
      throw std::runtime_error("Tensor '" + name + "': data_offsets exceed file data section");
    }
    const size_t nbytes = end - start;

    // Compute expected bytes from shape and dtype
    int64_t expected_elements = 1;
    for (auto d : shape_vec) expected_elements *= d;
    size_t expected_bytes = expected_elements * torch::elementSize(dtype);
    if (expected_bytes != nbytes) {
        throw std::runtime_error("Tensor '" + name + "': shape/dtype imply " +
            std::to_string(expected_bytes) + " bytes but data has " +
            std::to_string(nbytes));
    }
    auto tensor = torch::empty(shape_vec, torch::TensorOptions().dtype(dtype));

    // Seek to tensor data and read directly (no intermediate buffer)
    if (nbytes > 0) {
      file.seekg(static_cast<std::streamoff>(data_offset + start));
      file.read(reinterpret_cast<char*>(tensor.data_ptr()), static_cast<std::streamsize>(nbytes));
      if (!file) {
        throw std::runtime_error("Tensor '" + name + "': failed to read data");
      }
    }
    result[name] = tensor;
  }

  return result;
}

void save_safetensors(
    const std::unordered_map<std::string, torch::Tensor>& tensors,
    const std::string& path
) {
  // Sort tensor names for deterministic output
  std::vector<std::string> names;
  names.reserve(tensors.size());
  for (const auto& [name, _] : tensors) {
    names.push_back(name);
  }
  std::sort(names.begin(), names.end());

  // Build header and compute data offsets
  json header;
  size_t current_offset = 0;
  std::vector<std::pair<std::string, torch::Tensor>> ordered;

  for (const auto& name : names) {
    const auto& tensor = tensors.at(name);
    const auto contiguous = tensor.cpu().contiguous();
    const size_t nbytes = static_cast<size_t>(contiguous.nbytes());

    json tensor_info;
    tensor_info["dtype"] = dtype_to_string(contiguous.scalar_type());
    const std::vector<int64_t> shape(contiguous.sizes().begin(), contiguous.sizes().end());
    tensor_info["shape"] = shape;
    tensor_info["data_offsets"] = {current_offset, current_offset + nbytes};

    header[name] = tensor_info;
    ordered.emplace_back(name, contiguous);
    current_offset += nbytes;
  }

  const std::string header_str = header.dump();
  const uint64_t header_size = header_str.size();

  std::ofstream file(path, std::ios::binary);
  if (!file) throw std::runtime_error("Cannot create safetensors file: " + path);

  file.write(reinterpret_cast<const char*>(&header_size), 8);
  file.write(header_str.data(), static_cast<std::streamsize>(header_size));

  for (const auto& [name, tensor] : ordered) {
    file.write(
        reinterpret_cast<const char*>(tensor.data_ptr()),
        static_cast<std::streamsize>(tensor.nbytes())
    );
  }
}
