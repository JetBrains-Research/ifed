# JVM agent SDK redistribution review

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / JVM agent SDK redistribution review

The Maven Central candidate is the `:agent:factory:shadowJar` artifact. It contains an embedded `agent-worker.jar`, so this review covers both `:agent:factory:runtimeClasspath` and `:engine:sandbox:agent:service:runtimeClasspath`. The [inventory](../../agent/factory/licenses/agent-sdk-license-inventory.json) records 105 distinct resolved third-party coordinates, their declared license terms, and evidence. The inventory is conservative: it also includes dependencies supplied by the host and dependencies that may not survive shading. The [notice bundle](../../agent/factory/THIRD_PARTY_NOTICES.txt) preserves the pre-shading license and notice files and the [pinned source texts](../../agent/factory/licenses/SOURCES.txt). CI rejects changed coordinates, input notices, and pinned texts until they are reviewed.

## Distribution choices

| Component | Selected terms and action |
|---|---|
| `javax.annotation:javax.annotation-api:1.3.2` | CDDL 1.0. Preserve its headers and license and provide the exact-version covered source JAR linked in the notice bundle. |
| `ch.qos.logback:logback-classic:1.5.26` and `logback-core:1.5.26` | EPL 1.0. Include the complete license and a link to each exact-version source JAR. |
| `net.java.dev.jna:jna:5.5.0` and `jna-platform:5.5.0` | Apache-2.0. Preserve the separately licensed libffi native notice. These libraries are host-supplied for the outer SDK JAR. |
| `com.github.jnr:jffi:1.3.12` | Apache-2.0. Preserve its libffi native notice. |
| IFED seccomp helpers | Preserve the bundled musl copyright and permission notice. |

The reviewed outer JAR contains 27 native entries; the embedded worker contains 47. The outer JAR embeds `META-INF/ifed/LICENSE` and `META-INF/ifed/THIRD_PARTY_NOTICES.txt`. Sources and Javadoc artifacts include the same files. The bundle includes the exact-version source locations for CDDL and EPL components and the upstream license and native notices. The five source JAR URLs in the bundle were checked without authentication on 2026-10-29. A scan of the candidate JAR found no private hosted markers.

## Release gate

This is a review of an unpublished candidate. Before uploading a release, rebuild from the final source commit, rerun the inventory and notice checks, inspect both final JARs and their native entries, and verify the source URLs. Confirm that the published POM resolves the host-supplied runtime libraries in a clean consumer. Maven Central also requires complete POM metadata, source and Javadoc artifacts, signing, checksums, and access to the `org.jetbrains` namespace in the Central Portal. The signing and upload steps require a separate approval.
