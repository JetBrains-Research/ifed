cc_library(
    name = "crc32",
    srcs = ["crc32.cc"],
    hdrs = ["crc32.h"],
    visibility = ["//visibility:private"],
    deps = [
        "@abseil-cpp//absl/strings",
        "@zlib",
    ],
)

cc_test(
    name = "crc32_test",
    srcs = ["crc32_test.cc"],
    visibility = ["//visibility:private"],
    deps = [
        ":crc32",
        "@googletest//:gtest_main",
        "@zlib",
    ],
)

cc_library(
    name = "file-storage",
    srcs = ["file-storage.cc"],
    hdrs = ["file-storage.h"],
    visibility = ["//visibility:public"],
    deps = [
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/strings",
    ],
)

cc_test(
    name = "file-storage_test",
    srcs = [
        "file-storage_test.cc",
        "testfile-fixture.h",
    ],
    visibility = ["//visibility:private"],
    copts = ["-Wno-unused-function"],
    deps = [
        ":file-storage",
        ":testing-matchers",
        "@abseil-cpp//absl/strings",
        "@googletest//:gtest_main",
    ],
)

cc_library(
    name = "proto-data-store",
    srcs = [
        "proto-data-store.h",
        "status-macros.h",
    ],
    hdrs = ["proto-data-store.h"],
    visibility = ["//visibility:public"],
    deps = [
        ":crc32",
        ":file-storage",
        "@abseil-cpp//absl/base:core_headers",
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/synchronization",
        "@abseil-cpp//absl/strings",
        "@abseil-cpp//absl/strings:str_format",
    ],
)

cc_test(
    name = "proto-data-store_test",
    srcs = [
        "proto-data-store_test.cc",
        "testfile-fixture.h",
    ],
    visibility = ["//visibility:private"],
    copts = ["-Wno-unused-function"],
    deps = [
        ":file-storage",
        ":proto-data-store",
        ":test_cc_proto",
        ":testing-matchers",
        "@abseil-cpp//absl/strings",
        "@protobuf//:protobuf",
        "@googletest//:gtest_main",
    ],
)

cc_library(
    name = "testing-matchers",
    srcs = ["testing-matchers.h"],
    visibility = ["//visibility:private"],
    deps = [
        "@abseil-cpp//absl/status",
        "@abseil-cpp//absl/status:statusor",
        "@abseil-cpp//absl/strings",
        "@protobuf//:protobuf",
    ],
)

cc_proto_library(
    name = "test_cc_proto",
    visibility = ["//visibility:private"],
    deps = [":test_proto"],
)

proto_library(
    name = "test_proto",
    srcs = ["test.proto"],
    visibility = ["//visibility:private"],
)
