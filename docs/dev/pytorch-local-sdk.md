# Use an unpublished PyTorch SDK

[IFED](../../README.md) / [Docs](../README.md) / [Platform developers](README.md) / Local PyTorch SDK

Use a CLI and wheels built from the same checkout to try the current PyTorch quickstart before its SDK version is published. These commands build locally; they do not publish packages.

## Prepare the checkout

Install [uv](https://docs.astral.sh/uv/getting-started/installation/), JDK 17, a C++ toolchain, CMake, and [Rust/cargo](build.md#pytorch-agent-bridge-rust-toolchain). From the repository root:

```bash
export IFED_CHECKOUT="$PWD"
./gradlew :tool:shadowJar
make -C engine/pytorch/python wheels-pure wheel-native-host
```

If these artifacts have already been built from the current checkout, reuse them. The host wheel contains the native libraries for the machine where it was built.

## Run the quickstart with those artifacts

In the same shell:

```bash
export UV_FIND_LINKS="$IFED_CHECKOUT/engine/pytorch/python/dist"
ifed() { java -jar "$IFED_CHECKOUT"/tool/build/libs/tool-*-all.jar "$@"; }
cd "$(mktemp -d)"
```

Continue with [Create and run](../tasks/pytorch/quickstart.md#create-and-run). The shell function selects the locally built CLI; `UV_FIND_LINKS` lets both scaffolding and `uv run` resolve the unpublished SDK and ABI wheels. Start with a new task directory so an existing lock file does not retain registry packages.

This setup assumes one `tool-*-all.jar` in `tool/build/libs` and current wheels in `dist`. If using overrides from another development setup, unset `IFED_PYTHON_VENV` and `IFED_BRIDGE_PATH` first to exercise the packaged environment and native libraries.

For repository examples, use their existing launcher instead:

```bash
cd "$IFED_CHECKOUT/examples/pytorch-collect"
IFED_LOCAL_SDK=true ./run.sh test
```

`IFED_LOCAL_SDK` is interpreted by the example launchers. For a standalone scaffold or plain `uv run`, use `UV_FIND_LINKS` as above.

To finish, open a new shell or run `unset -f ifed` and `unset UV_FIND_LINKS IFED_CHECKOUT`.
