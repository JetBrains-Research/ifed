# Redistribution review for public releases

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / Redistribution review

This inventory identifies artifacts that IFED builds or redistributes. Record the upstream license text, required notices, and approval for each release form before publishing it. The repository license does not replace third-party licenses.

| Release form | Source in this repository | License evidence and review needed |
|---|---|---|
| PyTorch agent bridge archives | `engine/pytorch/agent/build.gradle.kts`, `engine/pytorch/agent/CMakeLists.txt` | [PyTorch license](https://github.com/pytorch/pytorch/blob/main/LICENSE) includes attribution and third-party terms. Inspect the exact CPU and CUDA libtorch archives, copied shared libraries, and bundled notices. |
| Rust tokenizer static library | `engine/pytorch/agent/src/main/rust/Cargo.toml`, `Cargo.lock` | [`tokenizers` 0.21.4](https://crates.io/crates/tokenizers/0.21.4) declares Apache-2.0; `onig` 6.5.3 and `onig_sys` 69.9.3 declare MIT. Inventory remaining transitive crates and carry required texts. |
| JSON C++ library | `engine/pytorch/agent/CMakeLists.txt` | [`nlohmann/json` license](https://github.com/nlohmann/json/blob/develop/LICENSE.MIT) is MIT. Include its notice with native archives. |
| Python SDK and ABI wheels | `engine/pytorch/python/{sdk,abi}` | Wheel contents, direct Python dependencies, and bundled native files |
| JVM CLI and agent SDK | `tool/build.gradle.kts`, `agent/factory/build.gradle.kts` | Shaded dependencies and notices included in the published JARs |
| Service images | Service Dockerfiles | Base image licenses, copied packages and native libraries, and image notice delivery |

For each artifact, retain the dependency inventory and license evidence used for review with the release record. Resolve any incompatible or unclear redistribution term before the public artifact is published. Repeat the review when dependency versions or bundled contents change.

The source-level checks above do not clear a binary for redistribution. The exact native archives, shaded JARs, wheels, and container images need a release-content review and any required third-party notices before public upload.
