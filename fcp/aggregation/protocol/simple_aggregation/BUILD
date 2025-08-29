# Copyright 2022 Google LLC
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Aggregation Protocol Package

load("//fcp:config.bzl", "FCP_COPTS")

package(
    default_visibility = ["//visibility:public"],
    licenses = ["notice"],  # Apache 2.0
)

cc_library(
    name = "latency_aggregator",
    hdrs = ["latency_aggregator.h"],
    copts = FCP_COPTS,
    deps = [
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/time",
    ],
)

cc_library(
    name = "cancelable_callback",
    srcs = ["cancelable_callback.cc"],
    hdrs = ["cancelable_callback.h"],
    copts = FCP_COPTS,
    deps = [
        "//fcp/base:clock",
        "@abseil-cpp//absl/time",
    ],
)

cc_test(
    name = "cancelable_callback_test",
    srcs = ["cancelable_callback_test.cc"],
    copts = FCP_COPTS,
    deps = [
        ":cancelable_callback",
        "//fcp/base:clock",
        "//fcp/base:simulated_clock",
        "@abseil-cpp//absl/synchronization",
        "@abseil-cpp//absl/time",
        "@googletest//:gtest_main",
    ],
)

cc_library(
    name = "simple_aggregation",
    srcs = [
        "simple_aggregation_protocol.cc",
    ],
    hdrs = [
        "simple_aggregation_protocol.h",
    ],
    copts = FCP_COPTS,
    deps = [
        ":cancelable_callback",
        ":latency_aggregator",
        "//fcp/aggregation/core:aggregator",
        "//fcp/aggregation/core:intrinsic",
        "//fcp/aggregation/protocol:aggregation_protocol",
        "//fcp/aggregation/protocol:cc_proto",
        "//fcp/aggregation/protocol:checkpoint_aggregator",
        "//fcp/aggregation/protocol:checkpoint_builder",
        "//fcp/aggregation/protocol:checkpoint_parser",
        "//fcp/aggregation/protocol:configuration_cc_proto",
        "//fcp/aggregation/protocol:resource_resolver",
        "//fcp/base",
        "//fcp/base:clock",
        "@abseil-cpp//absl/base:core_headers",
        "@abseil-cpp//absl/container:flat_hash_map",
        "@abseil-cpp//absl/memory",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/strings",
        "@abseil-cpp//absl/strings:cord",
        "@abseil-cpp//absl/strings:str_format",
        "@abseil-cpp//absl/synchronization",
        "@abseil-cpp//absl/time",
    ],
    alwayslink = 1,
)
