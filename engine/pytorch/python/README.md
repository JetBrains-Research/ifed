# PyTorch Python workspace

Task authors: start with the [PyTorch guides](../../../docs/tasks/pytorch/README.md). This directory is for developing and packaging the SDK and its runtime ABIs.

| Directory | Package | Role |
|---|---|---|
| `sdk/` | `ifed` | Authoring, compilation, local execution and remote client |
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

Source/editable installs require `IFED_BRIDGE_PATH` whenever native code is used.
For IDE test runs, set it to the absolute path of
`engine/pytorch/agent/build/native-libs` in the run configuration. Re-run
`make build-native` after changing the bridge or upgrading Torch; `make test`
does not rebuild native libraries.

An old `abi/agent/src/ifed_agent_abi/_native` directory is unused and can be
removed. Builds do not update or delete it. Installed wheels use their bundled
`_native` library without an override.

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
