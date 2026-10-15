# Python release publishing

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / Python publishing

The manual [Publish Python packages](../../.github/workflows/publish-python.yaml) workflow builds, checks, and smoke-tests the SDK, server ABI, and native agent ABI wheels on macOS arm64 and Linux x86_64 from any branch in this repository. Publishing jobs run only from `main`. Separate jobs publish each project to PyPI through GitHub Actions Trusted Publishing. No PyPI API token is stored in GitHub.

The first Linux agent ABI wheel targets `manylinux_2_39_x86_64` (glibc 2.39 or newer). The macOS wheel targets arm64 on macOS 11 or newer. The pinned `torch` dependency supplies the three libtorch shared libraries used by the agent bridge.

## One-time setup

1. In GitHub repository settings, create environments `pypi-ifed-server-abi`, `pypi-ifed-agent-abi`, and `pypi-ifed`. Restrict each environment to `main` and require an appropriate reviewer before release.
2. On PyPI, open **Account settings → Publishing → Add a new publisher → GitHub** and create a *pending* publisher for the new `ifed` project. For `ifed-agent-abi` and `ifed-server-abi`, add a publisher under each project's **Publishing** page if it still appears under **Your projects**; otherwise, use a pending publisher. Enter:

   | PyPI project | GitHub owner | Repository | Workflow filename | Environment |
   |---|---|---|---|---|
   | `ifed-server-abi` | `JetBrains-Research` | `ifed` | `publish-python.yaml` | `pypi-ifed-server-abi` |
   | `ifed-agent-abi` | `JetBrains-Research` | `ifed` | `publish-python.yaml` | `pypi-ifed-agent-abi` |
   | `ifed` | `JetBrains-Research` | `ifed` | `publish-python.yaml` | `pypi-ifed` |

   A pending publisher creates its project at first upload; it does not reserve the name in advance. Confirm `ifed` remains available before release. Do not configure or publish `ifed-sdk` as part of this release.

The environment names must match on both sites. Do not enter a PyPI password or token in GitHub. Add at least one additional PyPI owner or maintainer for account recovery.

## Release

1. Dispatch the workflow from the release branch and check the build and verification jobs. The publishing jobs must be skipped.
2. Merge the intended release commit to `main`; verify the Python package versions and the compatible pins in `ifed`.
3. Review [redistribution notices](redistribution-review.md) and the four built wheel payloads. The release workflow checks package versions, license files, native libraries, notices, and `twine check` before any publishing job runs.
4. Dispatch **Publish Python packages** from `main`. Approve the three protected GitHub environments after the verification job passes. The SDK publishes after both ABI projects.
5. Check both post-publish verification jobs, regenerate example locks against PyPI, then record wheel filenames and checksums in the release record.

Published versions are immutable. If a release needs correction, increment the affected package version and its dependent SDK pin, then run a new release.
