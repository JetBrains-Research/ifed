# Agent-hive image redistribution review

This review covers the Linux amd64 image built from
[`agent/hive/Dockerfile`](../../agent/hive/Dockerfile) with its default
`IFED_BRIDGE=none`. Refresh it when the runtime dependencies, build inputs,
native helper, or base image change. Other platforms and the separately
published agent bridge archive need their own release reviews.

| Image content | Review evidence and delivery |
|---|---|
| IFED modules | Apache-2.0; `/app/LICENSE` contains the repository license. |
| Shaded JVM runtime | The [reviewed Gradle inventory](../../agent/hive/licenses/agent-hive-license-inventory.json) records 258 external coordinates with license evidence. The Docker build compares its resolved runtime against this file and the [license and notice texts](../../agent/hive/licenses/agent-hive-embedded-notices.txt) extracted from the input JARs before shading. |
| JVM components requiring additional terms or source access | The [notice bundle](../../agent/hive/THIRD_PARTY_NOTICES.txt) selects EPL-1.0 for Logback, CDDL 1.0 or 1.1 for the listed Java EE libraries, and Apache-2.0 for JNA and jffi. It gives unauthenticated exact-version covered-source URLs. The [license directory](../../agent/hive/licenses/) carries those texts, JNA's bundled libffi notice, ASM's BSD license, both Netty version notices, Bouncy Castle terms, and other upstream texts. `SOURCES.txt` records text hashes and source URLs. |
| Native seccomp helpers | Built from IFED source. The static `seccomp-exec` helper includes musl 1.2.6; `/app/licenses/musl-COPYRIGHT.txt` supplies its license. The default image does not package the separately released PyTorch agent bridge. |
| Base image and installed Ubuntu packages | `eclipse-temurin:21-jre-noble` retains OpenJDK legal files under `/opt/java/openjdk/legal` and Ubuntu copyright files under `/usr/share/doc`, including `tini`, `iproute2`, and `util-linux`. |

The CDDL source links in the notice bundle returned HTTP 200 on 2026-10-27.
The six exact-version source JARs contain CDDL headers in their handwritten
Java files. Some generated `jaxb-impl` and `jersey-json` Java files have no
individual headers; the source JARs retain the upstream files unchanged.

The inspected shaded JAR contains native libraries from gRPC shaded Netty,
Netty epoll, JNA, jffi, Jansi, Conscrypt, zstd-jni, and Snappy Java. Their
input-JAR texts or separate upstream notices are retained. It contains the
Linux seccomp helpers but no PyTorch agent bridge binary. The bridge built
for diagnostic compilation in the build stage is not copied into the image.

The default image build needs public package sources only: Ubuntu, Maven
Central, PyPI, PyTorch, crates.io, and the pinned public `uv` image. It does
not need an IFED deployment token or hosted artifact registry. The optional
seeded and published bridge modes take a supplied build context and belong to
the agent bridge publication review.

Run the image review from the repository root:

```bash
docker build --platform linux/amd64 -f agent/hive/Dockerfile -t ifed-agent-hive-review .
bash script/release/verify-agent-hive-image.sh ifed-agent-hive-review
```

Before a public upload, record the image digest and source commit, verify
anonymous access by immutable digest, and publish a checked release manifest.
That is a separate step of [#430](https://github.com/JetBrains-Research/ifed/issues/430).
