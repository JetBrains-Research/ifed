# Copyright 2023 Google LLC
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

load("@grpc//bazel:cc_grpc_library.bzl", "cc_grpc_library")
load("@grpc//bazel:python_rules.bzl", "py_grpc_library", "py_proto_library")

package(
    default_visibility = ["//visibility:public"],
)

proto_library(
    name = "access_policy_proto",
    srcs = ["access_policy.proto"],
    deps = [
        "@oak//proto/attestation:reference_value_proto",
    ],
)

cc_proto_library(
    name = "access_policy_cc_proto",
    deps = [":access_policy_proto"],
)

proto_library(
    name = "verification_record_proto",
    srcs = ["verification_record.proto"],
    deps = [
        ":access_policy_proto",
        "@oak//proto/attestation:endorsement_proto",
        "@oak//proto/attestation:evidence_proto",
    ],
)

cc_proto_library(
    name = "verification_record_cc_proto",
    deps = [":verification_record_proto"],
)

proto_library(
    name = "blob_header_proto",
    srcs = ["blob_header.proto"],
)

cc_proto_library(
    name = "blob_header_cc_proto",
    deps = [":blob_header_proto"],
)

proto_library(
    name = "aggregation_client_payload_proto",
    srcs = ["aggregation_client_payload.proto"],
)

cc_proto_library(
    name = "aggregation_client_payload_cc_proto",
    deps = [":aggregation_client_payload_proto"],
)

proto_library(
    name = "ledger_proto",
    srcs = ["ledger.proto"],
    deps = [
        "@protobuf//:duration_proto",
        "@protobuf//:timestamp_proto",
        "@oak//proto/attestation:endorsement_proto",
        "@oak//proto/attestation:evidence_proto",
        "@oak//proto/micro_rpc:options_proto",
    ],
)

cc_proto_library(
    name = "ledger_cc_proto",
    deps = [":ledger_proto"],
)

proto_library(
    name = "pipeline_transform_proto",
    srcs = ["pipeline_transform.proto"],
    deps = [
        "@protobuf//:any_proto",
        "@oak//proto/attestation:evidence_proto",
        "@oak//proto/micro_rpc:options_proto",
    ],
)

cc_proto_library(
    name = "pipeline_transform_cc_proto",
    deps = [":pipeline_transform_proto"],
)

cc_grpc_library(
    name = "pipeline_transform_cc_grpc",
    srcs = [":pipeline_transform_proto"],
    generate_mocks = True,
    grpc_only = True,
    deps = [":pipeline_transform_cc_proto"],
)

py_proto_library(
    name = "pipeline_transform_py_proto",
    deps = [":pipeline_transform_proto"],
)

py_grpc_library(
    name = "pipeline_transform_py_grpc",
    srcs = [":pipeline_transform_proto"],
    deps = [":pipeline_transform_py_proto"],
)

proto_library(
    name = "sql_query_proto",
    srcs = ["sql_query.proto"],
    deps = ["//fcp/protos:plan_proto"],
)

java_lite_proto_library(
    name = "sql_query_java_proto_lite",
    deps = [":sql_query_proto"],
)
