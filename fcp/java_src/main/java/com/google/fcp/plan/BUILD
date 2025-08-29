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

package(
    default_visibility = ["//visibility:public"],
)

java_library(
    name = "plan",
    srcs = [
        "PhaseSession.java",
        "PlanSession.java",
    ],
    deps = [
        "//fcp/aggregation/core:tensor_java_proto",
        "//fcp/protos:plan_java_proto",
        "@maven//:com_google_code_findbugs_jsr305",
        "@maven//:com_google_guava_guava",
        "@protobuf//java/core",
    ],
)

java_library(
    name = "phase_v2",
    srcs = [
        "PhaseSessionV2.java",
    ],
    deps = [
        "//3p/autovalue",
        "//fcp/protos:plan_java_proto",
        "@maven//:com_google_auto_value_auto_value",
        "@maven//:com_google_code_findbugs_jsr305",
        "@maven//:com_google_guava_guava",
        "@protobuf//java/core",
    ],
)
