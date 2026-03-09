#pragma once

/**
 * Initialize the embedded CPython interpreter.
 * Sets sys.path to include the given venv's site-packages.
 * Thread-safe, idempotent — only initializes once.
 * Returns 0 on success, -1 on failure.
 */
int ensure_python_initialized(const char* venv_path, const char* runner_code);

/**
 * Run a server phase (init/prepare/aggregate/finalize) via embedded CPython.
 * The phase, server_py_path, and context_json are passed to the Python runner.
 * Returns 0 on success, -1 on failure.
 * On failure, get_last_python_error() returns the error message.
 */
int run_server_phase(const char* phase, const char* server_py_path, const char* context_json);

/**
 * Get the last Python error message after a failed call.
 * Returns an empty string if no error.
 */
const char* get_last_python_error();
