# Assigner image redistribution review

This review covers the Linux x86_64 assigner image. Refresh it whenever its runtime dependencies or Dockerfile change. The [reviewed inventory](../../assigner/server/licenses/assigner-license-inventory.json) records all 165 external `:assigner:server:runtimeClasspath` coordinates and license evidence. The [embedded texts](../../assigner/server/licenses/assigner-embedded-notices.txt) preserve license and notice files from the input JARs before shading.

The locally built shaded JAR contains 26 native libraries and 43 `LICENSE`/`NOTICE` entries. Shadow preserves duplicate paths, so the image delivers a separate [notice bundle](../../assigner/server/THIRD_PARTY_NOTICES.txt) and license directory at `/app`.

| Content | Review result |
|---|---|
| IFED assigner and project modules | Apache-2.0; repository `LICENSE` is copied into the image. |
| Gradle runtime dependencies | 165 reviewed coordinates. The image build compares freshly resolved dependencies and embedded notices with the reviewed files. |
| `javax.annotation:javax.annotation-api:1.3.2` | Distribute under CDDL 1.0, with the binary JAR's dual-license text and exact covered-source location in the notice bundle. |
| `ch.qos.logback:logback-{classic,core}:1.5.26` | Distribute under EPL 1.0, with the selected license and exact covered-source locations in the notice bundle. |
| BSD, MIT, CC0, Go-licensed dependencies | The notice bundle includes upstream attribution and terms for Protobuf, Google Auth/GAX, SLF4J, Nexus, Tally, ThreeTen, RE2/J, Checker Framework, HdrHistogram, and LatencyUtils. |
| Native libraries in the JAR | gRPC shaded Netty and BoringSSL, Netty epoll, Jansi, and Conscrypt. The image carries extracted embedded notices and separate Netty and Conscrypt notices. |
| Base image | `eclipse-temurin:21-jre-noble` retains OpenJDK legal files under `/opt/java/openjdk/legal` and Ubuntu package copyright files under `/usr/share/doc`, including `tini`. |

The inventory and extracted notices were checked against a fresh local Gradle build on 2026-10-20. Before public upload, build the final `linux/amd64` image, verify the `/app` notice files and base legal files, scan the image for hosted identifiers or credentials, and record its digest and source commit. This review clears only the assigner image; other artifact types need their own reviews.

The manually dispatched `release-assigner-pilot.yaml` workflow accepts an `assigner-pilot-vN` tag on `main`. It checks the built image's legal files and hosted markers before pushing that same image to GHCR, requires anonymous access to its immutable digest, and then publishes a prerelease manifest containing that digest and source commit. The pilot does not select or update a deployment.
