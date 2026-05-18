#include <pybind11/pybind11.h>
#include <pybind11/stl.h>
#include "training_loop.h"

namespace py = pybind11;

static void train(
    const std::string& model_path,
    const std::string& config_path,
    const std::string& input_state_path,
    const std::string& dataset_dir,
    const std::string& output_state_path,
    const std::string& device,
    const std::string& cache_dir
) {
    int result;
    {
        py::gil_scoped_release no_gil;
        result = pytorch_train(
            model_path.c_str(), config_path.c_str(),
            input_state_path.c_str(), dataset_dir.c_str(),
            output_state_path.c_str(), device.c_str(), cache_dir.c_str()
        );
    }
    if (result != 0) {
        throw std::runtime_error(get_last_training_error());
    }
}

static void run_builder(
    const std::string& builder_path,
    const std::string& base_dataset_path,
    const std::string& output_path,
    long generator_limit,
    const std::string& device
) {
    int result;
    {
        py::gil_scoped_release no_gil;
        result = pytorch_run_builder_record_by_record(
            builder_path.c_str(), base_dataset_path.c_str(),
            output_path.c_str(), generator_limit, device.c_str()
        );
    }
    if (result != 0) {
        throw std::runtime_error(get_last_training_error());
    }
}

static std::string detect_device() {
    return pytorch_gpu_device();
}

static std::string device_name() {
    return pytorch_gpu_device_name();
}

PYBIND11_MODULE(_native, m) {
    m.def("train", &train,
        py::arg("model_path"),
        py::arg("config_path"),
        py::arg("input_state_path"),
        py::arg("dataset_dir"),
        py::arg("output_state_path"),
        py::arg("device") = "cpu",
        py::arg("cache_dir") = ""
    );
    m.def("run_builder", &run_builder,
        py::arg("builder_path"),
        py::arg("base_dataset_path") = "",
        py::arg("output_path") = "",
        py::arg("generator_limit") = 10000,
        py::arg("device") = "cpu"
    );
    m.def("detect_device", &detect_device);
    m.def("device_name", &device_name);
}
