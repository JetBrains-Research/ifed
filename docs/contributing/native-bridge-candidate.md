# Native bridge release candidate

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / Native bridge candidate

The manual [Native bridge candidate](../../.github/workflows/native-bridge-candidate.yaml) workflow builds Linux x86_64 CPU and macOS arm64 CPU archives from one source revision. It uploads seven-day GitHub Actions artifacts in this repository. It does not create a release, push to a public registry, or change deployment.

Each artifact contains `<platform>-cpu.tar.gz`, its bare SHA-256 file, `bridge-version.txt`, and `torch-wheel.sha256` identifying the exact wheel used for notices. The archive has the same agent-library split as the existing bridge: the tool-only `*_play` library is supplied separately by `ifed-agent-abi`. It includes IFED's `LICENSE` and `THIRD_PARTY_NOTICES.txt` alongside the agent libraries. The workflow checks the bridge ABI lock, the source notice inventory, archive contents and checksum, private endpoint markers, and unpacking.

## Notice sources and review boundary

The archive embeds IFED's C++ bridge, the Rust tokenizer dependency graph, nlohmann/json, and shared libraries copied from the PyTorch 2.14.0 CPU libtorch distribution. The candidate notice file combines the reviewed [agent ABI native notices](../../engine/pytorch/python/abi/agent/THIRD_PARTY_NOTICES.txt) with every license file from a matching PyTorch CPU wheel on the build platform. The latter is downloaded from PyTorch's public wheel index during the candidate build; its exact filename and SHA-256 are retained with the archive. The libtorch ZIP itself does not supply a license directory.

Before public publication, compare the exact shared-library list from both candidates against the matching PyTorch distribution and confirm the wheel license bundle covers every copied library. In particular, review the license and runtime exception for macOS `libomp` and any Linux OpenMP runtime. Record the reviewed wheel filenames, wheel checksums, libtorch URLs, archive checksums, and source commit with the release. A successful candidate workflow proves packaging and integrity; it does not by itself approve public redistribution.

Until the repository is public, a candidate remains a restricted Actions artifact. The public destination in the [release contract](open-source-release-contract.md) is a versioned GitHub Release in this same repository. An interim public HTTPS mirror may be used only after its contents are compared byte for byte with the internal copy and anonymously downloaded by checksum.
