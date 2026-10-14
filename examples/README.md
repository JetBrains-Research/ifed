# IFED examples

PyTorch examples run directly as Python scripts using `ifed.build_train`, `ifed.build_collect`, `ifed.build_evaluate`, `ifed.submit`, and `ifed.session`. They default to local execution.

```bash
cd examples/pytorch-builder
./setup.sh
IFED_LOCAL_SDK=true ./run.sh test
./run.sh simulation
```

For an unpublished checkout, prepare [local SDK artifacts](../docs/dev/pytorch-local-sdk.md) before running. Start with the [quickstart](../docs/tasks/pytorch/quickstart.md) for a smaller walkthrough.

Kotlin examples use `ifed task play <dir>` or `ifed task run <dir> --server simulation`.

See the [catalog](../docs/examples/README.md) for the nine PyTorch examples and their feature coverage.

Run `./examples/test.sh test simulation docker` from the repository root. The harness shares environment and local-stack setup through `run-python.sh`; Docker is skipped if an earlier mode fails.

To run a PyTorch example against a federation with your locally built SDK, without publishing:

```bash
# From the repository root:
make -C engine/pytorch/python wheels-pure
cd examples/pytorch-collect
IFED_LOCAL_SDK=true ./run.sh remote https://ifed.example.org
```

`IFED_LOCAL_SDK=true` uses the wheels in `engine/pytorch/python/dist` for any target,
including server URLs. It requires an SDK wheel matching the checkout's
`engine/pytorch/python/VERSION`; rebuild after changing Python code. The runner reinstalls
the wheels even when their versions have not changed. Nothing is published.

With the variable unset, `test`, `simulation`, and `docker` use existing local wheels
when available; other targets use published packages. `IFED_LOCAL_SDK=false` selects
published packages for every target.

Simulation also uses the checkout's CLI JAR when available. With `IFED_LOCAL_SDK=true`,
a built JAR is required; build it from the repository root with `./gradlew :tool:shadowJar`.
With `IFED_LOCAL_SDK=false`, simulation uses the installed `ifed` on `PATH`.

On an interactive terminal, Python tasks show a slim progress bar and one completion
summary. `task.result()` waits and downloads the result; a separate `task.wait()` is
unnecessary. Routine package-sync output is quiet, while dependency errors stay visible.
