#pragma once
// GENERATED from engine/pytorch/contract/{config.schema.json,VERSION} — do not edit; re-run :engine:pytorch:common:generateContract.
#include <array>
#include <cstddef>
#include <cstdint>
#include <string_view>

namespace ifed::pytorch::contract {

inline constexpr int CONTRACT_MAJOR = 1;

// IFED state-blob discriminator: 4-byte magic + 4-byte LE version distinguishes IFED archives from raw torch::jit::pickle_save bytes
inline constexpr std::array<char, 4> TORCH_ARCHIVE_MAGIC = {'I', 'F', 'E', 'D'};
inline constexpr uint32_t TORCH_ARCHIVE_VERSION = 1;
inline constexpr size_t TORCH_ARCHIVE_HEADER_SIZE = 8;

inline constexpr int EVAL_STAGE_NO_STAGE = 0;
inline constexpr int EVAL_STAGE_BEFORE_TRAIN = 1;
inline constexpr int EVAL_STAGE_AFTER_EPOCH = 2;
inline constexpr int EVAL_STAGE_AFTER_TRAIN = 4;
inline constexpr int EVAL_STAGE_MIN = 1;
inline constexpr int EVAL_STAGE_MAX = 7;
inline constexpr double DATASET_FRAC_EXCLUSIVE_MIN = 0;
inline constexpr double DATASET_FRAC_EXCLUSIVE_MAX = 1;

} // namespace ifed::pytorch::contract
