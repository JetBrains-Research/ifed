# Copyright 2021 Google LLC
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

load("//fcp:config.bzl", "FCP_COPTS")

package(
    default_visibility = ["//visibility:public"],
    licenses = ["notice"],  # Apache 2.0
)

cc_library(
    name = "opstats_db",
    hdrs = ["opstats_db.h"],
    deps = [
        "//fcp/protos:opstats_cc_proto",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
    ],
)

cc_library(
    name = "opstats_logger",
    hdrs = ["opstats_logger.h"],
    deps = [
        ":opstats_db",
        "//fcp/client:interfaces",
        "//fcp/protos:federated_api_cc_proto",
        "//fcp/protos:opstats_cc_proto",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/strings",
        "@abseil-cpp//absl/time",
    ],
)

cc_library(
    name = "opstats_logger_impl",
    srcs = ["opstats_logger_impl.cc"],
    hdrs = ["opstats_logger_impl.h"],
    copts = FCP_COPTS + ["-Wno-deprecated-declarations"],
    deps = [
        ":opstats_db",
        ":opstats_logger",
        "//fcp/base:time_util",
        "//fcp/client:diag_codes_cc_proto",
        "//fcp/client:histogram_counters_cc_proto",
        "//fcp/client:interfaces",
        "//fcp/protos:federated_api_cc_proto",
        "//fcp/protos:opstats_cc_proto",
        "@abseil-cpp//absl/base:core_headers",
        "@abseil-cpp//absl/container:flat_hash_map",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/strings",
        "@abseil-cpp//absl/synchronization",
        "@abseil-cpp//absl/time",
        "@protobuf",
    ],
)

cc_test(
    name = "opstats_logger_impl_test",
    srcs = ["opstats_logger_impl_test.cc"],
    copts = ["-Wno-deprecated-declarations"],
    deps = [
        ":opstats_logger",
        ":opstats_logger_impl",
        ":pds_backed_opstats_db",
        "//fcp/base",
        "//fcp/base:time_util",
        "//fcp/client:diag_codes_cc_proto",
        "//fcp/client:histogram_counters_cc_proto",
        "//fcp/client:interfaces",
        "//fcp/client:test_helpers",
        "//fcp/client/engine:engine_cc_proto",
        "//fcp/protos:opstats_cc_proto",
        "//fcp/testing",
        "@abseil-cpp//absl/time",
        "@googletest//:gtest_main",
        "@protobuf",
        "@protodatastore_cpp//protostore:file-storage",
    ],
)

cc_library(
    name = "opstats_example_store",
    srcs = ["opstats_example_store.cc"],
    hdrs = ["opstats_example_store.h"],
    copts = ["-Wno-deprecated-declarations"],
    deps = [
        ":opstats_logger",
        ":opstats_utils",
        "//fcp/base",
        "//fcp/client:diag_codes_cc_proto",
        "//fcp/client:interfaces",
        "//fcp/client:simple_task_environment",
        "//fcp/client/engine:example_iterator_factory",
        "//fcp/protos:example_cc_proto",
        "//fcp/protos:feature_cc_proto",
        "//fcp/protos:federated_api_cc_proto",
        "//fcp/protos:opstats_cc_proto",
        "//fcp/protos:plan_cc_proto",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/strings",
        "@abseil-cpp//absl/time",
        "@protobuf",
    ],
)

cc_test(
    name = "opstats_example_store_test",
    srcs = ["opstats_example_store_test.cc"],
    copts = ["-Wno-deprecated-declarations"],
    deps = [
        ":opstats_example_store",
        "//fcp/client:diag_codes_cc_proto",
        "//fcp/client:simple_task_environment",
        "//fcp/client:test_helpers",
        "//fcp/testing",
        "@abseil-cpp//absl/container:flat_hash_map",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/strings",
        "@googletest//:gtest_main",
        "@protobuf",
    ],
)

cc_library(
    name = "opstats_utils",
    srcs = ["opstats_utils.cc"],
    hdrs = ["opstats_utils.h"],
    copts = ["-Wno-deprecated-declarations"],
    deps = [
        "//fcp/base",
        "//fcp/protos:federated_api_cc_proto",
        "//fcp/protos:opstats_cc_proto",
        "@abseil-cpp//absl/container:flat_hash_map",
        "@abseil-cpp//absl/strings",
        "@abseil-cpp//absl/time",
        "@protobuf",
        "@re2",
    ],
)

cc_test(
    name = "opstats_utils_test",
    srcs = ["opstats_utils_test.cc"],
    copts = ["-Wno-deprecated-declarations"],
    deps = [
        ":opstats_utils",
        "//fcp/protos:opstats_cc_proto",
        "//fcp/testing",
        "@abseil-cpp//absl/container:flat_hash_map",
        "@abseil-cpp//absl/time",
        "@googletest//:gtest_main",
        "@protobuf",
    ],
)

cc_library(
    name = "pds_backed_opstats_db",
    srcs = ["pds_backed_opstats_db.cc"],
    hdrs = ["pds_backed_opstats_db.h"],
    copts = ["-Wno-deprecated-declarations"],
    deps = [
        ":opstats_db",
        "//fcp/base",
        "//fcp/client:diag_codes_cc_proto",
        "//fcp/client:histogram_counters_cc_proto",
        "//fcp/client:interfaces",
        "//fcp/protos:opstats_cc_proto",
        "@abseil-cpp//absl/base:core_headers",
        "@abseil-cpp//absl/container:flat_hash_set",
        "@abseil-cpp//absl/memory",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/strings",
        "@abseil-cpp//absl/synchronization",
        "@abseil-cpp//absl/time",
        "@protobuf",
        "@protodatastore_cpp//protostore:file-storage",
        "@protodatastore_cpp//protostore:proto-data-store",
    ],
)

cc_test(
    name = "pds_backed_opstats_db_test",
    srcs = ["pds_backed_opstats_db_test.cc"],
    copts = ["-Wno-deprecated-declarations"],
    deps = [
        ":opstats_db",
        ":pds_backed_opstats_db",
        "//fcp/base",
        "//fcp/client:diag_codes_cc_proto",
        "//fcp/client:histogram_counters_cc_proto",
        "//fcp/client:test_helpers",
        "//fcp/client/engine:engine_cc_proto",
        "//fcp/protos:opstats_cc_proto",
        "//fcp/testing",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/strings",
        "@abseil-cpp//absl/synchronization",
        "@abseil-cpp//absl/time",
        "@googletest//:gtest_main",
        "@protobuf",
        "@protodatastore_cpp//protostore:file-storage",
    ],
)
