# PyTorch Python workspace

Task authors: start with the [PyTorch guides](../../../docs/tasks/pytorch/README.md). This directory is for developing and packaging the SDK and its runtime ABIs.

| Directory | Package | Role |
|---|---|---|
| `sdk/` | `ifed-sdk` | Authoring, compilation, local execution and remote client |
| `abi/agent/` | `ifed-agent-abi` | Python binding and platform-specific native agent bridge |
| `abi/server/` | `ifed-server-abi` | Server callback execution contract |

These form a uv workspace. SDK and ABI packages have independent versions; deployment/runtime requirements must respect their compatibility.

## Build and test

From this directory:

```bash
uv sync --all-packages
make build-native
make test
```

`make test` configures `IFED_BRIDGE_PATH` and prepares the Iris parquet fixture. For focused tests after native setup:

```bash
IFED_BRIDGE_PATH="$(pwd)/../agent/build/native-libs" \
uv run python -m pytest sdk/tests/test_task.py sdk/tests/test_remote_submit.py
```

Native builds require the [build prerequisites](../../../docs/dev/build.md). Keep Python source unchanged while tests run.

## Wheels

```bash
make wheels-pure
make wheel-native-host
```

These build into `dist` without publishing. `make wheels-native-linux` uses Docker for Linux variants; `make wheels` rebuilds the full set. Use [local SDK setup](../../../docs/dev/pytorch-local-sdk.md) to exercise packaged wheels from a fresh task directory.

PyPI releases use the manual [Trusted Publishing workflow](../../../docs/contributing/python-publishing.md).

## Implementation

[Engine architecture](../../../docs/dev/pytorch-engine.md) explains builders, compilation, artifacts and native execution. [SDK execution](../../../docs/dev/pytorch-sdk.md) explains handles, Futures, attachment and progress rendering.
