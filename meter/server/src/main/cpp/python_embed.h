#pragma once

/**
 * Explicitly preload libpython from an absolute path with RTLD_GLOBAL so
 * Python extension modules can resolve CPython symbols. Must be called before
 * ensure_python_initialized to take effect.
 * Returns 0 on success, -1 on failure (use get_last_python_error()).
 */
int preload_libpython_explicit(const char* path);

/**
 * Initialize the embedded CPython interpreter.
 * Sets sys.path to include the given venv's site-packages.
 * Thread-safe, idempotent — only initializes once.
 * Returns 0 on success, -1 on failure.
 */
int ensure_python_initialized(const char* venv_path, const char* runner_code, const char* python_home = "");

int run_ifed_meter(const char* func_name, const char* context_json);

/**
 * Get the last Python error message after a failed call.
 * Returns an empty string if no error.
 */
const char* get_last_python_error();
