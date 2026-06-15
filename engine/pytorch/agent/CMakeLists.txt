cmake_minimum_required(VERSION 3.18)
project(pytorch_agent_bridge CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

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

# --- Library target ---

set(CORE_SOURCES
    src/main/cpp/training_loop.cpp
    src/main/cpp/config.cpp
    src/main/cpp/dataset_reader.cpp
    src/main/cpp/safetensors.cpp
    src/main/cpp/string_column.cpp
    src/main/cpp/typed_columns.cpp
    src/main/cpp/dataset_class.cpp
    src/main/cpp/torch_library.cpp
)

# JNI bridge library — for JVM System.load()
add_library(pytorch_agent_bridge SHARED src/main/cpp/jni_bridge.cpp ${CORE_SOURCES})
target_include_directories(pytorch_agent_bridge PRIVATE ${JNI_INCLUDE_DIRS} src/main/cpp)
target_link_libraries(pytorch_agent_bridge PRIVATE ${TORCH_LIBRARIES} ${JNI_LIBRARIES} nlohmann_json::nlohmann_json)
target_compile_options(pytorch_agent_bridge PRIVATE -fvisibility=hidden)

# Standalone shared library — for Python ctypes (no JNI dependency)
add_library(pytorch_agent_bridge_play SHARED ${CORE_SOURCES})
target_include_directories(pytorch_agent_bridge_play PRIVATE src/main/cpp)
target_link_libraries(pytorch_agent_bridge_play PRIVATE ${TORCH_LIBRARIES} nlohmann_json::nlohmann_json)

# CLI executable — for Python subprocess (ifed test)
# Only built on macOS; Linux agents use the JNI bridge directly.
if(APPLE)
    add_executable(pytorch_train src/main/cpp/train_cli.cpp ${CORE_SOURCES})
    target_include_directories(pytorch_train PRIVATE src/main/cpp)
    target_link_libraries(pytorch_train PRIVATE ${TORCH_LIBRARIES} nlohmann_json::nlohmann_json)
endif()

set_property(TARGET pytorch_agent_bridge PROPERTY CXX_STANDARD 17)
set_property(TARGET pytorch_agent_bridge_play PROPERTY CXX_STANDARD 17)

if(APPLE)
    set_property(TARGET pytorch_train PROPERTY CXX_STANDARD 17)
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
    set_target_properties(pytorch_train PROPERTIES
        OUTPUT_NAME "pytorch_train-osx-aarch64"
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
