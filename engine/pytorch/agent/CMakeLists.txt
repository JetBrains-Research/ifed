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

# nlohmann/json
FetchContent_Declare(
    json
    URL https://github.com/nlohmann/json/releases/download/v3.11.3/json.tar.xz
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
)
FetchContent_MakeAvailable(json)

# tokenizers-cpp — we only fetch the SOURCE; its CMakeLists hard-requires
# msgpack+sentencepiece, so we bind directly to the Rust C FFI staticlib instead.
FetchContent_Declare(
    tokenizers_cpp
    GIT_REPOSITORY https://github.com/mlc-ai/tokenizers-cpp
    GIT_TAG c586c52f93f7b060753bd2388eb96a105cb7374d
)
FetchContent_GetProperties(tokenizers_cpp)
if(NOT tokenizers_cpp_POPULATED)
    FetchContent_Populate(tokenizers_cpp)
endif()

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

set(TOKENIZERS_RUST_SRC ${tokenizers_cpp_SOURCE_DIR}/rust)
set(TOKENIZERS_CARGO_TARGET_DIR ${CMAKE_CURRENT_BINARY_DIR}/tokenizers_cargo)
set(TOKENIZERS_RUST_LIB
    ${TOKENIZERS_CARGO_TARGET_DIR}/${TOKENIZERS_CARGO_TARGET}/release/libtokenizers_c.a)

find_program(CARGO_EXECUTABLE cargo HINTS "$ENV{HOME}/.cargo" PATH_SUFFIXES bin)

add_custom_command(
    OUTPUT ${TOKENIZERS_RUST_LIB}
    COMMAND ${CMAKE_COMMAND} -E env
        CARGO_TARGET_DIR=${TOKENIZERS_CARGO_TARGET_DIR}
        MACOSX_DEPLOYMENT_TARGET=${CMAKE_OSX_DEPLOYMENT_TARGET}
        ${CARGO_EXECUTABLE} build --release --target ${TOKENIZERS_CARGO_TARGET}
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
add_library(pytorch_agent_bridge SHARED src/main/cpp/jni_bridge.cpp ${CORE_SOURCES})
add_dependencies(pytorch_agent_bridge tokenizers_c_build)
target_include_directories(pytorch_agent_bridge PRIVATE ${JNI_INCLUDE_DIRS} src/main/cpp ${tokenizers_cpp_SOURCE_DIR}/include)
target_link_libraries(pytorch_agent_bridge PRIVATE ${TORCH_LIBRARIES} ${JNI_LIBRARIES} nlohmann_json::nlohmann_json ${TOKENIZERS_LINK_LIBS})
target_link_options(pytorch_agent_bridge PRIVATE ${TOKENIZERS_LINK_OPTIONS})
target_compile_options(pytorch_agent_bridge PRIVATE -fvisibility=hidden)

# Standalone shared library — for Python ctypes (no JNI dependency)
add_library(pytorch_agent_bridge_play SHARED ${CORE_SOURCES})
add_dependencies(pytorch_agent_bridge_play tokenizers_c_build)
target_include_directories(pytorch_agent_bridge_play PRIVATE src/main/cpp ${tokenizers_cpp_SOURCE_DIR}/include)
target_link_libraries(pytorch_agent_bridge_play PRIVATE ${TORCH_LIBRARIES} nlohmann_json::nlohmann_json ${TOKENIZERS_LINK_LIBS})
target_link_options(pytorch_agent_bridge_play PRIVATE ${TOKENIZERS_LINK_OPTIONS})

set_property(TARGET pytorch_agent_bridge PROPERTY CXX_STANDARD 20)
set_property(TARGET pytorch_agent_bridge_play PROPERTY CXX_STANDARD 20)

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
