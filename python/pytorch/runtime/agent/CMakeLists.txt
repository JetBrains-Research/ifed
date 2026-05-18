cmake_minimum_required(VERSION 3.18)
project(ifed_agent_native CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

include(FetchContent)
set(CMAKE_POLICY_VERSION_MINIMUM 3.5)

# Find torch from Python's site-packages
execute_process(
    COMMAND ${Python_EXECUTABLE} -c "import torch; print(torch.utils.cmake_prefix_path)"
    OUTPUT_VARIABLE TORCH_CMAKE_PREFIX
    OUTPUT_STRIP_TRAILING_WHITESPACE
)
list(APPEND CMAKE_PREFIX_PATH "${TORCH_CMAKE_PREFIX}")

find_package(Torch REQUIRED)
find_package(pybind11 REQUIRED)

FetchContent_Declare(
    json
    URL https://github.com/nlohmann/json/releases/download/v3.11.3/json.tar.xz
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
)
FetchContent_MakeAvailable(json)

# C++ sources from the canonical location
if(DEFINED IFED_ENGINE_CPP AND NOT IFED_ENGINE_CPP STREQUAL "")
    set(ENGINE_CPP ${IFED_ENGINE_CPP})
else()
    set(ENGINE_CPP ${CMAKE_CURRENT_SOURCE_DIR}/../../../../engine/pytorch/agent/src/main/cpp)
endif()
get_filename_component(ENGINE_CPP "${ENGINE_CPP}" ABSOLUTE)
if(NOT EXISTS "${ENGINE_CPP}/training_loop.h")
    message(FATAL_ERROR "Engine C++ sources not found at ${ENGINE_CPP}. Set IFED_ENGINE_CPP env var.")
endif()

file(GLOB CORE_SOURCES ${ENGINE_CPP}/*.cpp)
list(FILTER CORE_SOURCES EXCLUDE REGEX "jni_bridge\\.cpp$|train_cli\\.cpp$")

# Torch lib directory for rpath
execute_process(
    COMMAND ${Python_EXECUTABLE} -c "import torch; import os; print(os.path.join(torch.__path__[0], 'lib'))"
    OUTPUT_VARIABLE TORCH_LIB_DIR
    OUTPUT_STRIP_TRAILING_WHITESPACE
)

pybind11_add_module(_native cpp/bindings.cpp ${CORE_SOURCES})
target_include_directories(_native PRIVATE ${ENGINE_CPP})
target_link_libraries(_native PRIVATE ${TORCH_LIBRARIES} nlohmann_json::nlohmann_json)
set_target_properties(_native PROPERTIES
    INSTALL_RPATH "${TORCH_LIB_DIR}"
    BUILD_WITH_INSTALL_RPATH TRUE
)
install(TARGETS _native DESTINATION ifed_agent)
