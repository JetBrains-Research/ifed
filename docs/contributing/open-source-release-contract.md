# Open source release contract

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / Release contract

This document defines the target for publishing IFED from this repository. It does not describe the current installation process; the [open source roadmap](https://github.com/JetBrains-Research/ifed/issues?q=is%3Aissue+label%3Aopen-source-roadmap) tracks the changes needed to reach it.

The repository is licensed under [Apache-2.0](../../LICENSE). Each released artifact must also carry any notices required by its bundled dependencies.

## Repository and ownership

- Keep `JetBrains-Research/ifed` as the source repository. Preserve its issues and pull requests while removing private operational material before public access.
- JetBrains staging and production are deployments of IFED, not default destinations for users. Supply their credentials, project IDs, domains, and deployment values through existing private CI and configuration systems, outside the public Git tree. Do not create a second source repository.
- Retain the existing `org.jetbrains.ifed` JVM group and source packages for compatibility. A package rename requires a separate compatibility plan.

## Release milestones

| Milestone | Supported user journey | Release gate |
|---|---|---|
| Local preview | Run a published PyTorch plan in-process or play and simulate a Kotlin task using the published CLI | Both quickstarts pass on a clean machine without an account, Docker, cloud services, or a running Temporal installation |
| Self-hosted beta | Start a small persistent service from public images and submit a task to an explicit local endpoint | A task completes after a stack restart without private packages or credentials |
| Production release | Install IFED from public images with operator-provided identity, storage, TLS, and Temporal/PostgreSQL | A non-GKE deployment passes submission, agent, upgrade, and recovery tests |

The local preview is the first useful public release. Compose and production support follow their respective gates. Remote commands require an explicit endpoint or a user-configured alias; no released client silently contacts a JetBrains environment.

## Public artifact coordinates

| Artifact | Target location | Identity |
|---|---|---|
| Python SDK and runtime ABI packages | PyPI | `ifed-sdk`, `ifed-agent-abi`, `ifed-server-abi` |
| JVM agent SDK | Maven Central | `org.jetbrains.ifed:agent-factory` |
| CLI archive and native bridge archives | Releases in `JetBrains-Research/ifed` | Versioned assets with SHA-256 checksums |
| Service images | GHCR under `jetbrains-research` | Versioned `ifed-<service>` images, deployable by digest |

Components may retain independent versions. Each release must record the exact compatible package versions, image digests, and native bridge checksums. Operators may mirror the public artifacts to their own registries.

The former `999.9.9` dependency-confusion stubs have been removed, and the project owner confirmed continued Owner access to all three PyPI projects. Before publishing a real release, configure a release identity with more than one maintainer or a trusted publisher. Public package pages remain unavailable until a release is uploaded.

## Initial platform baseline

| Path | Initial supported platforms |
|---|---|
| PyTorch local execution and native agent bridge | macOS arm64 and Linux x86_64, CPU baseline |
| GPU bridge | CUDA on Linux x86_64 and MPS on macOS arm64, subject to hardware availability |
| Kotlin CLI and simulation | macOS arm64 and Linux x86_64 with Java 17 or newer; simulation also prepares a Python 3.13 executor environment with uv |
| Server containers | Linux x86_64 |

The published PyTorch environment uses Python 3.13 for task compilation and the server runtime. The SDK package metadata currently permits Python 3.10–3.13; clean-install verification determines which Python versions the local preview can advertise. Windows and Linux arm64 are outside the initial native support matrix.

## Support boundary

The local preview supports the two documented quickstarts. The self-hosted beta adds a durable single-host service. The production release adds the generic Helm installation. Experimental hardware and cloud-specific deployment overlays do not expand this support boundary until their release gates pass.

Published source, builds, installers, examples, and default configuration must require no JetBrains account, private registry, GCP project, or JetBrains-hosted IFED service. Public attribution and the existing JVM namespace do not grant a runtime dependency on JetBrains infrastructure.
