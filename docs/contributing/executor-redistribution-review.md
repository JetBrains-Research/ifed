# Executor image redistribution review

This review covers the Linux x86_64 executor image built from
[`executor/server/Dockerfile`](../../executor/server/Dockerfile). Refresh it when
its runtime dependencies, Python environment, native build inputs, or base image
change. It does not clear any other service image or platform for publication.

| Image content | Review evidence and delivery |
|---|---|
| IFED executor and project modules | Apache-2.0; `/app/LICENSE` contains the repository license. |
| Shaded JVM runtime | The [reviewed Gradle inventory](../../executor/server/licenses/executor-license-inventory.json) records 162 external coordinates and evidence. The Docker build compares freshly resolved dependencies against this file and the [license and notice texts](../../executor/server/licenses/executor-embedded-notices.txt) extracted from their binary JARs before shading. |
| JVM components needing additional attribution | The [notice bundle](../../executor/server/THIRD_PARTY_NOTICES.txt) and [license directory](../../executor/server/licenses/) carry the selected Logback EPL-1.0 and javax.annotation-api CDDL 1.0 terms, covered-source locations, and the BSD/MIT/CC0/Go license texts and notices for the other components. |
| Python 3.13.14 and installed wheels | The [Python inventory](../../executor/server/licenses/executor-python-inventory.json) records all 13 installed versions and 148 license-file hashes. The [lock file](../../executor/server/executor-python.lock) records reviewed public wheel sources and archive hashes for the release build. The wheel license files remain in `/opt/pytorch-venv`, and the CPython license is at `/app/licenses/cpython-LICENSE.txt`. The managed Python installation is build `20260718` from python-build-standalone. Its [upstream component license set](../../executor/server/licenses/python-build-standalone/) covers linked components including OpenSSL 3, SQLite, Tcl/Tk, libffi, and zlib. The image also retains Python and pip vendor license files under `/opt/python`. The image build checks the inventory after provisioning. |
| Native server bridge and seccomp helpers | The bridge and helpers are built from IFED source. The static `seccomp-exec` helper includes musl 1.2.6; `/app/licenses/musl-COPYRIGHT.txt` supplies its license. |
| Base image and installed Ubuntu packages | `eclipse-temurin:21-jre-noble` retains OpenJDK legal files under `/opt/java/openjdk/legal` and Ubuntu copyright files under `/usr/share/doc`, including `tini`, `iproute2`, and `util-linux`. |

The inspected shaded JAR contains 22 native `.so`/`.dylib` entries, including IFED bridges and helpers, gRPC shaded Netty, Netty epoll, Jansi, and Conscrypt. Their input JAR notices are retained.

The final image does not contain the `uv` executable used during its Python
build stage. The verifier checks the final image, the shaded JAR's Linux native
resources, the installed Python wheel set, retained notices, and hosted markers.

Run the image review from the repository root:

```bash
docker build --platform linux/amd64 -f executor/server/Dockerfile -t ifed-executor-review .
bash script/release/verify-executor-image.sh ifed-executor-review
```

Before a public upload, record the final image digest and source commit, confirm
anonymous access to the immutable digest, and publish a checked release manifest.
That publication belongs to a separate step of [#430](https://github.com/JetBrains-Research/ifed/issues/430).
