#include "safetensors.h"
#include "config_enums.h"
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <limits>
#include <nlohmann/json.hpp>
#include <stdexcept>
#include <vector>

#include <torch/csrc/jit/serialization/pickle.h>
#include <torch/script.h>

using json = nlohmann::json;

static constexpr size_t MAX_HEADER_SIZE = 100 * 1024 * 1024; // 100 MB

// TORCH_ARCHIVE_MAGIC/VERSION/HEADER_SIZE are single-sourced from config_enums.h.
static_assert(ifed::pytorch::contract::TORCH_ARCHIVE_MAGIC.size() + 4 == ifed::pytorch::contract::TORCH_ARCHIVE_HEADER_SIZE, "IFED header layout is magic + 4-byte LE version");
static constexpr size_t MAX_TORCH_ARCHIVE_SIZE = 16ULL * 1024 * 1024 * 1024;

// HIGH-1: blind fstream would follow a symlink and clobber arbitrary files.
static void check_not_symlink(const std::string& path) {
  const std::filesystem::path p(path);
  std::error_code ec;
  const auto st = std::filesystem::symlink_status(p, ec);
  if (!std::filesystem::exists(st)) return;
  if (ec) {
    throw std::runtime_error(
        "Failed to check symlink status of '" + path + "': " + ec.message());
  }
  if (std::filesystem::is_symlink(st)) {
    throw std::runtime_error(
        "Refusing to write through symlink at '" + path +
        "' (safetensors.cpp). Delete the symlink if the location is intentional."
    );
  }
}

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

std::pair<std::unordered_map<std::string, torch::Tensor>, std::unordered_map<std::string, std::string>>
load_safetensors_with_metadata(const std::string& path) {
  std::ifstream file(path, std::ios::binary);
  if (!file) throw std::runtime_error("Cannot open safetensors file: " + path);

  file.seekg(0, std::ios::end);
  const size_t file_size = file.tellg();
  file.seekg(0);

  if (file_size < 8) throw std::runtime_error("Safetensors file too small: " + path);

  uint64_t header_size = 0;
  file.read(reinterpret_cast<char*>(&header_size), 8);
  if (!file) throw std::runtime_error("Failed to read safetensors header size");
  if (header_size > MAX_HEADER_SIZE) {
    throw std::runtime_error("Safetensors header too large: " + std::to_string(header_size));
  }
  if (8 + header_size > file_size) {
    throw std::runtime_error("Safetensors header size exceeds file size");
  }

  std::string header_str(header_size, '\0');
  file.read(header_str.data(), static_cast<std::streamsize>(header_size));
  if (!file) throw std::runtime_error("Failed to read safetensors header");

  const auto header = json::parse(header_str);
  const size_t data_offset = 8 + header_size;
  const size_t data_size = file_size - data_offset;

  std::unordered_map<std::string, torch::Tensor> result;
  std::unordered_map<std::string, std::string> metadata;
  for (const auto& [name, info] : header.items()) {
    if (name == "__metadata__") {
      if (info.is_object()) {
        for (const auto& [k, v] : info.items()) {
          if (v.is_string()) metadata[k] = v.get<std::string>();
        }
      }
      continue;
    }

    const auto dtype = dtype_from_string(info["dtype"].get<std::string>());
    const auto shape_vec = info["shape"].get<std::vector<int64_t>>();
    const auto offsets = info["data_offsets"].get<std::vector<size_t>>();
    if (offsets.size() != 2) {
      throw std::runtime_error("Tensor '" + name + "': data_offsets must have 2 elements");
    }

    const size_t start = offsets[0];
    const size_t end = offsets[1];

    if (end < start) {
      throw std::runtime_error("Tensor '" + name + "': end offset < start offset");
    }
    if (end > data_size) {
      throw std::runtime_error("Tensor '" + name + "': data_offsets exceed file data section");
    }
    const size_t nbytes = end - start;

    // Overflow-safe shape validation: a malicious header with shape [2^33, 2^31]
    // would silently overflow int64, so torch::empty allocates a small tensor
    // while the loader writes an attacker-chosen byte count.
    constexpr int64_t MAX_DIM = 1LL << 40;
    int64_t expected_elements = 1;
    for (auto d : shape_vec) {
      if (d < 0) {
        throw std::runtime_error(
            "Tensor '" + name + "': negative dimension size " + std::to_string(d));
      }
      if (d > MAX_DIM) {
        throw std::runtime_error(
            "Tensor '" + name + "': dimension size " + std::to_string(d) +
            " exceeds MAX_DIM (" + std::to_string(MAX_DIM) + ")");
      }
      if (d != 0 && expected_elements > std::numeric_limits<int64_t>::max() / d) {
        throw std::runtime_error(
            "Tensor '" + name + "': shape product overflows int64");
      }
      expected_elements *= d;
    }
    const int64_t elem_size = static_cast<int64_t>(torch::elementSize(dtype));
    if (expected_elements > 0 &&
        elem_size > std::numeric_limits<int64_t>::max() / expected_elements) {
      throw std::runtime_error(
          "Tensor '" + name + "': byte count overflows int64");
    }
    const int64_t expected_bytes_signed = expected_elements * elem_size;
    const size_t expected_bytes = static_cast<size_t>(expected_bytes_signed);
    if (expected_bytes != nbytes) {
        throw std::runtime_error("Tensor '" + name + "': shape/dtype imply " +
            std::to_string(expected_bytes) + " bytes but data has " +
            std::to_string(nbytes));
    }
    auto tensor = torch::empty(shape_vec, torch::TensorOptions().dtype(dtype));

    if (nbytes > 0) {
      file.seekg(static_cast<std::streamoff>(data_offset + start));
      file.read(reinterpret_cast<char*>(tensor.data_ptr()), static_cast<std::streamsize>(nbytes));
      if (!file) {
        throw std::runtime_error("Tensor '" + name + "': failed to read data");
      }
    }
    result[name] = tensor;
  }

  return {std::move(result), std::move(metadata)};
}

std::unordered_map<std::string, torch::Tensor> load_safetensors(const std::string& path) {
  return load_safetensors_with_metadata(path).first;
}

void save_safetensors_with_metadata(
    const std::unordered_map<std::string, torch::Tensor>& tensors,
    const std::unordered_map<std::string, std::string>& metadata,
    const std::string& path
) {
  check_not_symlink(path);

  // Sort for deterministic output.
  std::vector<std::string> names;
  names.reserve(tensors.size());
  for (const auto& [name, _] : tensors) {
    names.push_back(name);
  }
  std::sort(names.begin(), names.end());

  json header;
  if (!metadata.empty()) {
    json meta_obj = json::object();
    for (const auto& [k, v] : metadata) {
      meta_obj[k] = v;
    }
    header["__metadata__"] = meta_obj;
  }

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

void save_safetensors(
    const std::unordered_map<std::string, torch::Tensor>& tensors,
    const std::string& path
) {
  save_safetensors_with_metadata(tensors, {}, path);
}

// Asymmetric wire: agent writes single-blob (IFED magic + pickle_save), server
// writes zip-archive (torch.jit.save of a wrapper module). torch::jit::load is
// an RCE vector via __reduce__; defenses are size cap, symlink rejection, and
// the IValue type whitelist below.

namespace {

void write_torch_archive_header(std::ofstream& out) {
  out.write(ifed::pytorch::contract::TORCH_ARCHIVE_MAGIC.data(),
            static_cast<std::streamsize>(ifed::pytorch::contract::TORCH_ARCHIVE_MAGIC.size()));
  // Byte-by-byte LE write avoids host-endianness assumptions.
  const uint32_t v = ifed::pytorch::contract::TORCH_ARCHIVE_VERSION;
  std::array<char, 4> ver_bytes = {
      static_cast<char>(v & 0xFFu),
      static_cast<char>((v >> 8) & 0xFFu),
      static_cast<char>((v >> 16) & 0xFFu),
      static_cast<char>((v >> 24) & 0xFFu),
  };
  out.write(ver_bytes.data(), static_cast<std::streamsize>(ver_bytes.size()));
}

static constexpr int MAX_RECURSE_DEPTH = 64;

// Move all tensors in an IValue tree to CPU so the server (which may lack the
// agent's device — MPS, CUDA) can deserialize the archive.
c10::IValue move_ivalue_to_cpu(const c10::IValue& v, int depth = 0) {
  if (depth > MAX_RECURSE_DEPTH) {
    throw std::runtime_error(
        "IValue nesting depth exceeds the safety cap (" +
        std::to_string(MAX_RECURSE_DEPTH) + ") in move_ivalue_to_cpu");
  }
  if (v.isTensor()) {
    auto t = v.toTensor();
    if (t.device().type() == c10::kCPU) return v;
    return c10::IValue(t.cpu());
  }
  if (v.isTuple()) {
    const auto& tuple = v.toTupleRef();
    const auto& elems = tuple.elements();
    std::vector<c10::IValue> cpu_elems;
    cpu_elems.reserve(elems.size());
    for (const auto& e : elems) {
      cpu_elems.push_back(move_ivalue_to_cpu(e, depth + 1));
    }
    auto tt = tuple.type<c10::TupleType>();
    return c10::ivalue::Tuple::createNamed(std::move(cpu_elems), std::move(tt));
  }
  if (v.isList()) {
    auto list = v.toList();
    c10::impl::GenericList cpu_list(list.elementType());
    cpu_list.reserve(list.size());
    for (const auto& e : list) {
      cpu_list.push_back(move_ivalue_to_cpu(e, depth + 1));
    }
    return cpu_list;
  }
  if (v.isGenericDict()) {
    auto dict = v.toGenericDict();
    c10::impl::GenericDict cpu_dict(dict.keyType(), dict.valueType());
    cpu_dict.reserve(dict.size());
    for (const auto& entry : dict) {
      cpu_dict.insert(
          move_ivalue_to_cpu(entry.key(), depth + 1),
          move_ivalue_to_cpu(entry.value(), depth + 1));
    }
    return cpu_dict;
  }
  return v;
}

// Reject any IValue type outside the whitelist before it reaches user code.
void validate_ivalue_whitelist(const c10::IValue& v, int depth = 0) {
  if (depth > MAX_RECURSE_DEPTH) {
    throw std::runtime_error(
        "Torch archive nesting depth exceeds the safety cap (" +
        std::to_string(MAX_RECURSE_DEPTH) + ")"
    );
  }
  if (v.isNone() || v.isInt() || v.isDouble() || v.isBool()
      || v.isString() || v.isTensor()) {
    return;
  }
  if (v.isList()) {
    for (const auto& elem : v.toListRef()) {
      validate_ivalue_whitelist(elem, depth + 1);
    }
    return;
  }
  if (v.isTuple()) {
    for (const auto& elem : v.toTupleRef().elements()) {
      validate_ivalue_whitelist(elem, depth + 1);
    }
    return;
  }
  if (v.isGenericDict()) {
    for (const auto& entry : v.toGenericDict()) {
      validate_ivalue_whitelist(entry.key(), depth + 1);
      validate_ivalue_whitelist(entry.value(), depth + 1);
    }
    return;
  }
  throw std::runtime_error(
      std::string("Torch archive contains rejected IValue type: ") +
      v.tagKind() +
      " (only Tensor/int/double/bool/str/List/Tuple/Dict/NamedTuple are accepted)"
  );
}

}  // namespace

void write_state_for_server(const c10::IValue& value, const std::string& path) {
  check_not_symlink(path);

  c10::IValue cpu_value = move_ivalue_to_cpu(value);
  std::vector<char> payload = torch::jit::pickle_save(cpu_value);
  const size_t total_size = ifed::pytorch::contract::TORCH_ARCHIVE_HEADER_SIZE + payload.size();
  if (total_size > MAX_TORCH_ARCHIVE_SIZE) {
    throw std::runtime_error(
        "Torch archive too large: " + std::to_string(total_size) +
        " bytes > " + std::to_string(MAX_TORCH_ARCHIVE_SIZE) + " (cap)");
  }

  // Atomic .tmp -> rename so a crash mid-write leaves the previous archive intact.
  const std::string tmp_path = path + ".tmp";
  check_not_symlink(tmp_path);
  {
    std::ofstream file(tmp_path, std::ios::binary | std::ios::trunc);
    if (!file) {
      throw std::runtime_error(
          "Cannot create torch archive (tmp): " + tmp_path);
    }
    write_torch_archive_header(file);
    if (!payload.empty()) {
      file.write(payload.data(), static_cast<std::streamsize>(payload.size()));
    }
    if (!file) {
      throw std::runtime_error(
          "Failed to write torch archive (tmp): " + tmp_path);
    }
  }
  std::error_code rename_ec;
  std::filesystem::rename(tmp_path, path, rename_ec);
  if (rename_ec) {
    std::error_code rm_ec;
    std::filesystem::remove(tmp_path, rm_ec);
    throw std::runtime_error(
        "Failed to rename torch archive '" + tmp_path + "' -> '" + path +
        "': " + rename_ec.message());
  }
}

c10::IValue read_state_from_server(const std::string& path) {
  check_not_symlink(path);
  {
    const std::filesystem::path parent =
        std::filesystem::path(path).parent_path();
    if (!parent.empty()) {
      std::error_code ec;
      const auto st = std::filesystem::symlink_status(parent, ec);
      if (!ec && std::filesystem::is_symlink(st)) {
        throw std::runtime_error(
            "Refusing to read torch archive from symlinked parent dir '" +
            parent.string() + "'");
      }
    }
  }

  std::error_code size_ec;
  const auto file_size_v = std::filesystem::file_size(path, size_ec);
  if (size_ec) {
    throw std::runtime_error(
        "Cannot stat torch archive '" + path + "': " + size_ec.message());
  }
  const size_t file_size = static_cast<size_t>(file_size_v);
  if (file_size > MAX_TORCH_ARCHIVE_SIZE) {
    throw std::runtime_error(
        "Torch archive too large: " + std::to_string(file_size) +
        " bytes > " + std::to_string(MAX_TORCH_ARCHIVE_SIZE) + " (cap)");
  }

  std::ifstream sniff(path, std::ios::binary);
  if (!sniff) {
    throw std::runtime_error("Cannot open torch archive: " + path);
  }
  std::array<char, 4> magic{};
  sniff.read(magic.data(), magic.size());
  sniff.close();

  static constexpr std::array<char, 4> ZIP_MAGIC = {'P', 'K', '\x03', '\x04'};
  if (magic == ZIP_MAGIC) {
    torch::jit::Module module = torch::jit::load(path, c10::kCPU);
    const auto type_name = module.type()->name();
    const std::string class_name = type_name ? type_name->name() : std::string();
    if (class_name != "_StateWrapper") {
      throw std::runtime_error(
          "Untrusted state archive contains unexpected module class: " + class_name
      );
    }
    c10::IValue v = module.attr("state");
    validate_ivalue_whitelist(v);
    return v;
  }
  if (magic == ifed::pytorch::contract::TORCH_ARCHIVE_MAGIC) {
    if (file_size < ifed::pytorch::contract::TORCH_ARCHIVE_HEADER_SIZE) {
      throw std::runtime_error(
          "Torch archive '" + path + "' has IFED magic but is shorter than the header"
      );
    }
    std::ifstream file(path, std::ios::binary);
    if (!file) {
      throw std::runtime_error("Cannot open torch archive: " + path);
    }
    file.seekg(static_cast<std::streamoff>(ifed::pytorch::contract::TORCH_ARCHIVE_HEADER_SIZE));
    std::vector<char> payload(file_size - ifed::pytorch::contract::TORCH_ARCHIVE_HEADER_SIZE);
    if (!payload.empty()) {
      file.read(payload.data(), static_cast<std::streamsize>(payload.size()));
    }
    c10::IValue v = torch::jit::pickle_load(payload);
    validate_ivalue_whitelist(v);
    return v;
  }
  throw std::runtime_error(
      "Unrecognized torch archive format at '" + path + "'"
  );
}
