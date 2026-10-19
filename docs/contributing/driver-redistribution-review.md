# Driver image redistribution review

This review covers the Linux x86_64 driver pilot built from IFED commit `2e64fb775302cc8c1b9b534e5d831f582f2aec14`. Refresh it when the driver runtime dependencies or Dockerfile change. The [reviewed inventory](../../driver/server/licenses/driver-license-inventory.json) records all 165 external Gradle `:driver:server:runtimeClasspath` coordinates and the Maven or embedded license evidence for each. The [embedded texts](../../driver/server/licenses/driver-embedded-notices.txt) retain license and notice files extracted from the input JARs before shading.

The driver shaded JAR built from this commit is 83 MB and contains 21 native libraries and 42 `LICENSE`/`NOTICE` entries. Shadow preserves duplicate paths, so those entries alone are not a usable per-component notice bundle. The public image must deliver `THIRD_PARTY_NOTICES.txt` at `/app/THIRD_PARTY_NOTICES.txt` and include it in the driver JAR or next to the JAR.

| Content | Review result |
|---|---|
| IFED driver and project modules | Apache-2.0; use the repository `LICENSE`. |
| Gradle runtime dependencies | 165 coordinates in the inventory; most declare Apache-2.0. The notice bundle must list every coordinate and reproduce the applicable third-party license and notice texts. |
| `javax.annotation:javax.annotation-api:1.3.2` | Dual CDDL 1.0 / GPLv2 with classpath exception according to the exact binary JAR’s `META-INF/LICENSE.txt`; the source header links to Oracle’s `CDDL+GPL-1.1` page. Its [exact source JAR](https://repo.maven.apache.org/maven2/javax/annotation/javax.annotation-api/1.3.2/javax.annotation-api-1.3.2-sources.jar) and `META-INF/LICENSE.txt` contain the terms. State the chosen license and covered-source location in the notice bundle. |
| `ch.qos.logback:logback-{classic,core}:1.5.26` | Dual EPL 1.0 / LGPL 2.1. Supply the selected license text, copyright and [classic](https://repo.maven.apache.org/maven2/ch/qos/logback/logback-classic/1.5.26/logback-classic-1.5.26-sources.jar) and [core](https://repo.maven.apache.org/maven2/ch/qos/logback/logback-core/1.5.26/logback-core-1.5.26-sources.jar) source locations. |
| BSD, MIT, CC0 and Go-licensed dependencies | Record the exact upstream attributions and terms in the notice bundle, including Protobuf, Google Auth/GAX, SLF4J, Nexus, Tally, ThreeTen, RE2/J, Checker Framework, HdrHistogram and LatencyUtils. |
| Native libraries in the JAR | gRPC shaded Netty and BoringSSL, Netty epoll, Jansi, and Conscrypt. Preserve their embedded and upstream native notices; the embedded text capture includes gRPC's BoringSSL and Tomcat native license files. |
| `com/google/api/client/googleapis/google.{jks,p12}` | Both files come from the upstream `com.google.api-client:google-api-client:2.7.2` binary JAR. They are not IFED deployment keys. Retain their upstream provenance in the release record. |
| Base image | `eclipse-temurin:21-jre-noble` retains OpenJDK legal files under `/opt/java/openjdk/legal` and Ubuntu package copyright files under `/usr/share/doc`; the installed `tini` package has `/usr/share/doc/tini/copyright`. Verify these paths in the built pilot image. |

Before public upload, rebuild on Linux x86_64, compare the resolved coordinates with the reviewed inventory, inspect the final image for the notice bundle and base legal files, and scan it for hosted identifiers or credentials. Record the image digest, source commit, and notice inventory with the pilot release. A driver-only pilot does not clear the other service images, CLI, SDK, or native bridge for publication.

On 2026-10-19 a local `linux/amd64` Docker build passed the inventory and extracted-notice checks and scanned the shaded JAR. The resulting runtime image included `/app/THIRD_PARTY_NOTICES.txt`, the license bundle, Ubuntu `tini` copyright, and OpenJDK legal files; `/app` had no scanned hosted markers. Repeat these checks on the final release commit before upload.
