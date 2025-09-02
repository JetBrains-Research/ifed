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

package(default_visibility = ["//visibility:public"])


java_plugin(
    name = "immutables_processor",
    generates_api = True,
    deps = [
        "@maven//:org_immutables_value",
    ],
    processor_class = "org.immutables.processor.ProxyProcessor",
)

java_library(
    name = "immutables",
    exported_plugins = [
        ":immutables_processor",
    ],
    neverlink = 1,
    exports = [
        "@maven//:org_immutables_value",
        "@maven//:org_immutables_value_annotations",
    ],
)

java_library(
    name = "constants",
    srcs = [
        "Constants.java",
    ],
    deps = [],
)

java_library(
    name = "unique_id_generator",
    srcs = [
        "UniqueIdGenerator.java",
    ],
    deps = [
    ],
)

java_library(
    name = "guid_unique_id_generator",
    srcs = [
        "GuidUniqueIdGenerator.java",
    ],
    deps = [
        ":unique_id_generator",
        "@maven//:org_springframework_spring_context",
    ],
)

java_library(
    name = "random_generator",
    srcs = [
        "RandomGenerator.java",
    ],
    deps = [
    ],
)

java_library(
    name = "java_util_random_generator",
    srcs = [
        "JavaUtilRandomGenerator.java",
    ],
    deps = [
        ":random_generator",
        "@maven//:org_springframework_spring_context",
    ],
)

java_library(
    name = "exceptions",
    srcs = [
        "Exceptions.java",
        "AggregationException.java",
        "EngineException.java",
    ],
    deps = [
        # todo: support, for now too hard
        # "@privacy_sandbox_coordinator_services_and_shared_libraries//:crypto_client",
        ":non_retryable_exception",
        "@maven//:com_google_guava_guava",
    ],
)

java_library(
    name = "compression_utils",
    srcs = [
        "CompressionUtils.java",
    ],
)

java_library(
    name = "non_retryable_exception",
    srcs = [
        "NonRetryableException.java",
    ],
)

java_library(
    name = "proto_parser",
    srcs = [
        "ProtoParser.java",
    ],
    deps = [
        "@maven//:com_google_guava_guava",
        "@maven//:com_google_protobuf_protobuf_java",
        "@maven//:com_google_protobuf_protobuf_java_util",
    ],
)
