cmake_minimum_required(VERSION 3.18)
project(pytorch_agent_bridge CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# The published wheel is tagged macosx_11_0, so the dylib has to load there; cargo is given the
# same target below, which is what keeps the Rust objects from warning at link time. Unconditional:
# a guard on the variable reads the cache an earlier configure wrote and would never update it.
if(APPLE)
    set(CMAKE_OSX_DEPLOYMENT_TARGET "11.0" CACHE STRING "" FORCE)
endif()

# --- Dependencies ---

include(FetchContent)
set(CMAKE_POLICY_VERSION_MINIMUM 3.5)

# libtorch
find_package(Torch REQUIRED)

# JNI
find_package(JNI REQUIRED)
find_package(Java 17 REQUIRED COMPONENTS Development)
find_package(Python3 REQUIRED COMPONENTS Interpreter)

set(ABI_HEADER ${CMAKE_CURRENT_SOURCE_DIR}/src/main/cpp/training_loop.h)
set(JNI_SOURCE ${CMAKE_CURRENT_SOURCE_DIR}/src/main/java/NativeBridge.java)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${ABI_HEADER} ${JNI_SOURCE})
file(SHA256 ${ABI_HEADER} IFED_C_ABI)
file(READ ${JNI_SOURCE} JNI_DECLARATIONS)
string(SHA256 IFED_JNI_ABI "${IFED_C_ABI}${JNI_DECLARATIONS}")
configure_file(src/main/cpp/native_abi_config.h.in generated/native_abi_config.h @ONLY)

set(JNI_HEADER ${CMAKE_CURRENT_BINARY_DIR}/generated/org_jetbrains_ifed_engine_pytorch_agent_NativeBridge.h)
add_custom_command(
    OUTPUT ${JNI_HEADER}
    COMMAND ${Java_JAVAC_EXECUTABLE} --release 17 -h ${CMAKE_CURRENT_BINARY_DIR}/generated
        -d ${CMAKE_CURRENT_BINARY_DIR}/jni-classes ${JNI_SOURCE}
    DEPENDS ${JNI_SOURCE}
    VERBATIM
)
add_custom_target(check_native_bindings ALL
    COMMAND ${Python3_EXECUTABLE} ${CMAKE_CURRENT_SOURCE_DIR}/generate_bindings.py --check
    VERBATIM
)

# nlohmann/json. FetchContent's own fetch has no retry, and one 504 from github.com fails the
# whole build, so the archive is pulled here and the declare below reads the local copy.
set(JSON_ARCHIVE ${CMAKE_CURRENT_BINARY_DIR}/json-3.11.3.tar.xz)
set(JSON_SHA256 d6c65aca6b1ed68e7a182f4757257b107ae403032760ed6ef121c9d55e81757d)
foreach(attempt RANGE 1 3)
    if(NOT EXISTS ${JSON_ARCHIVE})
        file(DOWNLOAD
            https://github.com/nlohmann/json/releases/download/v3.11.3/json.tar.xz
            ${JSON_ARCHIVE}
            STATUS json_status
        )
        list(GET json_status 0 json_error)
        list(GET json_status 1 json_message)
        if(json_error)
            file(REMOVE ${JSON_ARCHIVE})
        endif()
    endif()
    if(EXISTS ${JSON_ARCHIVE})
        file(SHA256 ${JSON_ARCHIVE} json_sha)
        if(json_sha STREQUAL "${JSON_SHA256}")
            break()
        endif()
        # A 5xx from github.com is a successful transfer of an error page, so only the hash tells.
        set(json_message "checksum mismatch")
        file(REMOVE ${JSON_ARCHIVE})
    endif()
    message(STATUS "nlohmann/json download attempt ${attempt} failed: ${json_message}")
    execute_process(COMMAND ${CMAKE_COMMAND} -E sleep 5)
endforeach()
if(NOT EXISTS ${JSON_ARCHIVE})
    message(FATAL_ERROR "nlohmann/json could not be downloaded after 3 attempts")
endif()

FetchContent_Declare(
    json
    URL ${JSON_ARCHIVE}
    URL_HASH SHA256=${JSON_SHA256}
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
)
FetchContent_MakeAvailable(json)

if(APPLE)
    if(CMAKE_SYSTEM_PROCESSOR MATCHES "arm64|aarch64")
        set(TOKENIZERS_CARGO_TARGET aarch64-apple-darwin)
    else()
        set(TOKENIZERS_CARGO_TARGET x86_64-apple-darwin)
    endif()
elseif(CMAKE_SYSTEM_PROCESSOR MATCHES "arm64|aarch64")
    set(TOKENIZERS_CARGO_TARGET aarch64-unknown-linux-gnu)
else()
    set(TOKENIZERS_CARGO_TARGET x86_64-unknown-linux-gnu)
endif()

set(TOKENIZERS_RUST_SRC ${CMAKE_CURRENT_SOURCE_DIR}/src/main/rust)
set(TOKENIZERS_CARGO_TARGET_DIR ${CMAKE_CURRENT_BINARY_DIR}/tokenizers_cargo)
set(TOKENIZERS_RUST_LIB
    ${TOKENIZERS_CARGO_TARGET_DIR}/${TOKENIZERS_CARGO_TARGET}/release/libifed_tokenizers.a)

find_program(CARGO_EXECUTABLE cargo HINTS "$ENV{HOME}/.cargo" PATH_SUFFIXES bin REQUIRED)
file(GLOB_RECURSE TOKENIZERS_RUST_SOURCES CONFIGURE_DEPENDS ${TOKENIZERS_RUST_SRC}/src/*.rs)

add_custom_command(
    OUTPUT ${TOKENIZERS_RUST_LIB}
    COMMAND ${CMAKE_COMMAND} -E env
        CARGO_TARGET_DIR=${TOKENIZERS_CARGO_TARGET_DIR}
        MACOSX_DEPLOYMENT_TARGET=${CMAKE_OSX_DEPLOYMENT_TARGET}
        ${CARGO_EXECUTABLE} build --locked --release --target ${TOKENIZERS_CARGO_TARGET}
    DEPENDS ${TOKENIZERS_RUST_SOURCES} ${TOKENIZERS_RUST_SRC}/Cargo.toml ${TOKENIZERS_RUST_SRC}/Cargo.lock
    WORKING_DIRECTORY ${TOKENIZERS_RUST_SRC}
    COMMENT "Building tokenizers Rust staticlib (${TOKENIZERS_CARGO_TARGET})"
    VERBATIM
)
add_custom_target(tokenizers_c_build DEPENDS ${TOKENIZERS_RUST_LIB})

if(APPLE)
    set(TOKENIZERS_LINK_OPTIONS "LINKER:-force_load,${TOKENIZERS_RUST_LIB}")
    set(TOKENIZERS_LINK_LIBS "-framework Security" "-framework CoreFoundation" "-framework SystemConfiguration")
else()
    set(TOKENIZERS_LINK_OPTIONS
        "LINKER:--whole-archive" ${TOKENIZERS_RUST_LIB} "LINKER:--no-whole-archive")
    set(TOKENIZERS_LINK_LIBS ${CMAKE_DL_LIBS})
endif()

# --- Library target ---

set(CORE_SOURCES
    src/main/cpp/native_abi.cpp
    src/main/cpp/failure_detail.cpp
    src/main/cpp/training_loop.cpp
    src/main/cpp/config.cpp
    src/main/cpp/dataset_reader.cpp
    src/main/cpp/safetensors.cpp
    src/main/cpp/string_column.cpp
    src/main/cpp/typed_columns.cpp
    src/main/cpp/dataset_class.cpp
    src/main/cpp/tokenizer.cpp
    src/main/cpp/torch_library.cpp
    src/main/cpp/param_transfer.cpp
)

# JNI bridge library — for JVM System.load()
add_library(pytorch_agent_bridge SHARED src/main/cpp/jni_bridge.cpp ${JNI_HEADER} ${CORE_SOURCES})
add_dependencies(pytorch_agent_bridge tokenizers_c_build check_native_bindings)
target_include_directories(pytorch_agent_bridge PRIVATE ${JNI_INCLUDE_DIRS} src/main/cpp ${CMAKE_CURRENT_BINARY_DIR}/generated)
target_link_libraries(pytorch_agent_bridge PRIVATE ${TORCH_LIBRARIES} ${JNI_LIBRARIES} nlohmann_json::nlohmann_json ${TOKENIZERS_LINK_LIBS})
target_link_options(pytorch_agent_bridge PRIVATE ${TOKENIZERS_LINK_OPTIONS})
target_compile_options(pytorch_agent_bridge PRIVATE -fvisibility=hidden)

# Standalone shared library — for Python ctypes (no JNI dependency)
add_library(pytorch_agent_bridge_play SHARED ${CORE_SOURCES})
add_dependencies(pytorch_agent_bridge_play tokenizers_c_build check_native_bindings)
target_include_directories(pytorch_agent_bridge_play PRIVATE src/main/cpp ${CMAKE_CURRENT_BINARY_DIR}/generated)
target_link_libraries(pytorch_agent_bridge_play PRIVATE ${TORCH_LIBRARIES} nlohmann_json::nlohmann_json ${TOKENIZERS_LINK_LIBS})
target_link_options(pytorch_agent_bridge_play PRIVATE ${TOKENIZERS_LINK_OPTIONS})

set_property(TARGET pytorch_agent_bridge PROPERTY CXX_STANDARD 20)
set_property(TARGET pytorch_agent_bridge_play PROPERTY CXX_STANDARD 20)

add_executable(jni_boundary_test EXCLUDE_FROM_ALL
    src/test/cpp/jni_boundary_test.cpp src/main/cpp/jni_bridge.cpp ${JNI_HEADER})
target_include_directories(jni_boundary_test PRIVATE ${JNI_INCLUDE_DIRS}
    src/main/cpp ${CMAKE_CURRENT_BINARY_DIR}/generated)
set_target_properties(jni_boundary_test PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/tests")

if(APPLE)
    set_target_properties(pytorch_agent_bridge PROPERTIES
        OUTPUT_NAME "pytorch_agent_bridge-osx-aarch64"
        SUFFIX ".dylib"
        INSTALL_RPATH "@loader_path"
        BUILD_WITH_INSTALL_RPATH TRUE
    )
    set_target_properties(pytorch_agent_bridge_play PROPERTIES
        OUTPUT_NAME "pytorch_agent_bridge_play-osx-aarch64"
        SUFFIX ".dylib"
        INSTALL_RPATH "@loader_path"
        BUILD_WITH_INSTALL_RPATH TRUE
    )
elseif(UNIX)
    execute_process(COMMAND uname -m OUTPUT_VARIABLE ARCH OUTPUT_STRIP_TRAILING_WHITESPACE)
    set_target_properties(pytorch_agent_bridge PROPERTIES
        OUTPUT_NAME "pytorch_agent_bridge-linux-${ARCH}"
        SUFFIX ".so"
        INSTALL_RPATH "$ORIGIN"
        BUILD_WITH_INSTALL_RPATH TRUE
    )
    set_target_properties(pytorch_agent_bridge_play PROPERTIES
        OUTPUT_NAME "pytorch_agent_bridge_play-linux-${ARCH}"
        SUFFIX ".so"
        INSTALL_RPATH "$ORIGIN"
        BUILD_WITH_INSTALL_RPATH TRUE
    )
endif()

option(IFED_DATASET_SANITIZERS "Build dataset boundary tests with ASan and UBSan" OFF)
if(IFED_DATASET_SANITIZERS)
    enable_testing()
    add_executable(dataset_validation_test
        src/test/cpp/dataset_validation_test.cpp
        src/main/cpp/failure_detail.cpp
        src/main/cpp/dataset_class.cpp
        src/main/cpp/string_column.cpp
        src/main/cpp/typed_columns.cpp
        src/main/cpp/torch_library.cpp
        src/main/cpp/tokenizer.cpp)
    add_dependencies(dataset_validation_test tokenizers_c_build)
    target_include_directories(dataset_validation_test PRIVATE src/main/cpp)
    target_link_libraries(dataset_validation_test PRIVATE ${TORCH_LIBRARIES} ${TOKENIZERS_LINK_LIBS} nlohmann_json::nlohmann_json)
    target_compile_options(dataset_validation_test PRIVATE -fsanitize=address,undefined -fno-omit-frame-pointer)
    target_link_options(dataset_validation_test PRIVATE ${TOKENIZERS_LINK_OPTIONS} -fsanitize=address,undefined)
    add_test(NAME dataset_validation COMMAND dataset_validation_test)
    set_tests_properties(dataset_validation PROPERTIES
        ENVIRONMENT "ASAN_OPTIONS=detect_leaks=0;UBSAN_OPTIONS=halt_on_error=1")
endif()
