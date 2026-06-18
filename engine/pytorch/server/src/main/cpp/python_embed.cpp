#include "python_embed.h"
#include <Python.h>
#include <string>
#include <cstring>
#include <mutex>
#include <dlfcn.h>
#include <glob.h>

static std::once_flag python_init_flag;
static bool python_ready = false;
static bool libpython_explicit_loaded = false;
static thread_local std::string last_error;

static std::string capture_python_error() {
    if (!PyErr_Occurred()) return "";
    PyObject *type, *value, *traceback;
    PyErr_Fetch(&type, &value, &traceback);
    PyErr_NormalizeException(&type, &value, &traceback);

    std::string msg;
    if (value) {
        PyObject* str = PyObject_Str(value);
        if (str) {
            const char* utf8 = PyUnicode_AsUTF8(str);
            if (utf8) msg = utf8;
            Py_DecRef(str);
        }
    }

    // Try to get formatted traceback
    if (traceback) {
        PyObject* tb_module = PyImport_ImportModule("traceback");
        if (tb_module) {
            PyObject* format_func = PyObject_GetAttrString(tb_module, "format_exception");
            if (format_func) {
                PyObject* result = PyObject_CallFunctionObjArgs(format_func, type, value, traceback, nullptr);
                if (result) {
                    PyObject* sep = PyUnicode_FromString("");
                    if (sep) {
                        PyObject* joined = PyUnicode_Join(sep, result);
                        Py_DecRef(sep);
                        if (joined) {
                            const char* utf8 = PyUnicode_AsUTF8(joined);
                            if (utf8) msg = utf8;
                            Py_DecRef(joined);
                        }
                    }
                    Py_DecRef(result);
                }
                Py_DecRef(format_func);
            }
            Py_DecRef(tb_module);
        }
    }

    Py_DecRef(type);
    Py_DecRef(value);
    Py_DecRef(traceback);
    return msg;
}

// Make sys.path hermetic to the venv, then add venv site-packages via site.addsitedir.
// libpython is dlopened from the system Python, so Py_Initialize seeds
// sys.path with the system's site-packages — strip those before adding ours.
static int configure_venv_path(const char* venv_path) {
    PyObject* sys_path = PySys_GetObject("path");  // borrowed ref
    if (!sys_path) {
        last_error = "Failed to get sys.path";
        return -1;
    }

    std::string venv_prefix(venv_path);
    Py_ssize_t i = PyList_Size(sys_path);
    while (i-- > 0) {
        PyObject* entry = PyList_GetItem(sys_path, i);  // borrowed ref
        if (!entry || !PyUnicode_Check(entry)) continue;
        const char* s = PyUnicode_AsUTF8(entry);
        if (!s) { PyErr_Clear(); continue; }
        if (strstr(s, "/site-packages") != nullptr &&
            strncmp(s, venv_prefix.c_str(), venv_prefix.size()) != 0) {
            PyList_SetSlice(sys_path, i, i + 1, nullptr);
        }
    }

    PyObject* glob_module = PyImport_ImportModule("glob");
    if (!glob_module) {
        last_error = "Failed to import glob module";
        return -1;
    }

    PyObject* glob_func = PyObject_GetAttrString(glob_module, "glob");
    Py_DecRef(glob_module);
    if (!glob_func) {
        last_error = "Failed to get glob.glob function";
        return -1;
    }

    // Build the pattern: venv_path + "/lib/python3.*/site-packages"
    std::string pattern = venv_prefix + "/lib/python3.*/site-packages";
    PyObject* pattern_obj = PyUnicode_FromString(pattern.c_str());
    PyObject* matches = PyObject_CallFunctionObjArgs(glob_func, pattern_obj, nullptr);
    Py_DecRef(glob_func);
    Py_DecRef(pattern_obj);

    if (!matches) {
        last_error = "Failed to glob for site-packages";
        return -1;
    }

    // site.addsitedir processes .pth files so editable installs (uv workspace _editable_impl_*.pth) resolve; a bare sys.path insert does not read them.
    PyObject* site_module = PyImport_ImportModule("site");
    if (!site_module) {
        last_error = "Failed to import site module";
        Py_DecRef(matches);
        return -1;
    }
    PyObject* addsitedir = PyObject_GetAttrString(site_module, "addsitedir");
    Py_DecRef(site_module);
    if (!addsitedir) {
        last_error = "Failed to get site.addsitedir function";
        Py_DecRef(matches);
        return -1;
    }

    Py_ssize_t n = PyList_Size(matches);
    for (Py_ssize_t i = 0; i < n; i++) {
        PyObject* path = PyList_GetItem(matches, i);  // borrowed ref
        PyObject* rv = PyObject_CallFunctionObjArgs(addsitedir, path, nullptr);
        if (!rv) {
            last_error = capture_python_error();
            Py_DecRef(addsitedir);
            Py_DecRef(matches);
            return -1;
        }
        Py_DecRef(rv);
    }
    Py_DecRef(addsitedir);

    Py_DecRef(matches);
    return 0;
}

// Pre-load libpython with RTLD_GLOBAL so Python extension modules
// (e.g. safetensors, torch) can resolve CPython symbols like Py_DecRef.
// Used as fallback when no explicit libpython path was provided.
static void preload_libpython_auto() {
    glob_t g;
    if (glob("/usr/lib/*/libpython3*.so.1.0", 0, nullptr, &g) == 0 && g.gl_pathc > 0) {
        dlopen(g.gl_pathv[0], RTLD_LAZY | RTLD_GLOBAL);
    }
    globfree(&g);
}

// Explicitly preload libpython from a caller-provided absolute path. Used by
// the JNI bridge to resolve libpython at runtime via venv probing — avoids the
// build host's specific Python framework being baked into the dylib.
// Returns 0 on success, -1 on failure (last_error populated).
int preload_libpython_explicit(const char* path) {
    if (!path || *path == '\0') {
        last_error = "preload_libpython_explicit: empty path";
        return -1;
    }
    void* handle = dlopen(path, RTLD_LAZY | RTLD_GLOBAL);
    if (!handle) {
        const char* err = dlerror();
        last_error = std::string("dlopen failed for ") + path + ": " + (err ? err : "unknown error");
        return -1;
    }
    libpython_explicit_loaded = true;
    return 0;
}

static wchar_t* python_home_wstr = nullptr;

int ensure_python_initialized(const char* venv_path, const char* runner_code, const char* python_home) {
    std::call_once(python_init_flag, [&]() {
        if (!libpython_explicit_loaded) {
            preload_libpython_auto();
        }
        if (*python_home != '\0') {
            python_home_wstr = Py_DecodeLocale(python_home, nullptr);
            if (python_home_wstr) {
                Py_SetPythonHome(python_home_wstr);
            }
        }
        Py_Initialize();
        if (!Py_IsInitialized()) {
            last_error = "Failed to initialize CPython";
            return;
        }

        if (configure_venv_path(venv_path) != 0) {
            return;
        }

        if (PyRun_SimpleString(runner_code) != 0) {
            last_error = "Failed to load Python runner code";
            return;
        }

        python_ready = true;

        // Release the GIL so other threads (JNI calls from JUnit/worker threads)
        // can acquire it via PyGILState_Ensure()
        PyEval_SaveThread();
    });

    return python_ready ? 0 : -1;
}

int run_server_phase(const char* phase, const char* server_py_path, const char* context_json) {
    if (!python_ready) {
        last_error = "Python interpreter not initialized";
        return -1;
    }

    // Acquire the GIL for this thread — required when calling CPython from
    // non-Python threads (JNI calls from JUnit worker / sandbox worker threads)
    PyGILState_STATE gstate = PyGILState_Ensure();

    PyObject* main_module = PyImport_AddModule("__main__");
    if (!main_module) {
        last_error = capture_python_error();
        PyGILState_Release(gstate);
        return -1;
    }

    PyObject* main_dict = PyModule_GetDict(main_module);
    PyObject* run_func = PyDict_GetItemString(main_dict, "run_phase");
    if (!run_func || !PyCallable_Check(run_func)) {
        last_error = "run_phase function not found in Python runner";
        PyGILState_Release(gstate);
        return -1;
    }

    PyObject* args = PyTuple_New(3);
    PyTuple_SetItem(args, 0, PyUnicode_FromString(phase));
    PyTuple_SetItem(args, 1, PyUnicode_FromString(server_py_path));
    PyTuple_SetItem(args, 2, PyUnicode_FromString(context_json));

    PyObject* result = PyObject_CallObject(run_func, args);
    Py_DecRef(args);

    if (!result) {
        last_error = capture_python_error();
        PyGILState_Release(gstate);
        return -1;
    }

    Py_DecRef(result);
    PyGILState_Release(gstate);
    return 0;
}

const char* get_last_python_error() {
    return last_error.c_str();
}
