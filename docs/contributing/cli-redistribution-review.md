# CLI redistribution review

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / CLI redistribution review

This review tracks the exact dependencies resolved for `:tool:runtimeClasspath` on 2026-10-18. The [inventory](cli-license-inventory.json) records 283 distinct third-party Maven coordinates, their declared license terms, and the Maven POM or source file used as evidence. Six platform variants resolved under duplicate coordinates and are listed once. CI runs `./gradlew --init-script script/release/cli-inventory.init.gradle :tool:writeThirdPartyRuntimeInventory` and `script/release/check_cli_inventory.py` to reject changed dependencies until the inventory is reviewed again. The [primary-source review](cli-license-primary-sources.md) records the distribution choices and evidence. The inventory alone is not a redistribution approval.

## License families

Most artifacts declare Apache-2.0, MIT, or BSD terms. The following terms require attention when assembling the CLI notices and source offer:

| Component | Declared terms | Review action |
|---|---|---|
| `javax.servlet.jsp:jsp-api:2.1` | CDDL-1.0 in the source headers | Include the CDDL license and preserve source headers; provide the covered source. |
| `javax.annotation:javax.annotation-api:1.3.2` | CDDL or GPLv2 with classpath exception | Record the selected distribution terms and include the corresponding text. |
| `com.github.pjfanning:jersey-json:1.22.0`, `com.sun.xml.bind:jaxb-impl:2.2.3-1`, `javax.xml.bind:jaxb-api:2.2.12`, `com.sun.jersey.contribs:jersey-guice:1.19.4` | CDDL or GPLv2 with classpath exception | Confirm the applicable CDDL version and preserve upstream notices and source availability. |
| `ch.qos.logback:logback-classic:1.5.26`, `ch.qos.logback:logback-core:1.5.26` | EPL-1.0 or LGPL | Select one distribution option and include its text and notices. |
| `net.java.dev.jna:jna:5.18.1`, `net.java.dev.jna:jna-platform:5.18.1` | Apache-2.0 or LGPL | Use the Apache-2.0 option and preserve native-library notices. |
| Jetty ALPN and WebSocket modules | Apache-2.0 or EPL-1.0 | Use the Apache-2.0 option and preserve module notices. |
| `jakarta.activation:jakarta.activation-api:1.2.2` | EDL-1.0 | Include the license text and any upstream notices. |
| `org.bouncycastle:bcprov-jdk18on:1.78.1` | Bouncy Castle Licence | Include the upstream license and attribution. |

The runtime inventory includes many server-side libraries because the CLI embeds local simulation services. The [embedded license and notice texts](cli-embedded-notices.txt) preserve the texts found in the resolved binary JARs before shading; many dependencies provide no such file. The release JAR includes macOS and Linux PyTorch server bridges, Linux seccomp binaries, and native binaries from Netty, JNA, jffi, Snappy, Jansi, zstd-jni, Conscrypt, and the Kotlin compiler's relocated LZ4 and Jansi code. These are not fully described by Maven POM metadata alone.

The [CLI notice bundle](../../tool/THIRD_PARTY_NOTICES.txt) combines the 283 coordinate names and declared license choices, the pre-shading texts, and the [pinned upstream texts](../../tool/licenses/SOURCES.txt). `render_cli_notices.py --check` verifies the output and every upstream text hash in CI. CDDL 1.0 is selected for `javax.annotation-api` and `jsp-api`; CDDL 1.1 is selected for the Jersey and JAXB components; EPL 1.0 is selected for Logback; Apache-2.0 is selected for JNA and jffi. The exact-version CDDL and EPL source JAR URLs are in the bundle and were checked without authentication on 2026-10-29. The Kotlin compiler notice, its embedded LZ4 C BSD license, and the JNA/jffi libffi permission notice are included.

A two-platform review candidate was assembled with `script/release/package-cli.sh` from the #431 CLI branch and the same server bridge sources as main. `check-cli.py` passed. The archive's notice matched the reviewed file byte for byte, and its JAR contained 152 native payloads, including the 55,888-byte macOS arm64 and 33,152-byte Linux x86_64 server bridges. All 974 class files from the six CDDL input JARs were present and byte-identical in the assembled JAR. This candidate is not a published release. The final source commit must be rebuilt and checked after the #431 client change merges.

## Before the first GitHub Release

1. Compare the inventory with the final shaded JAR and regenerate it if dependencies change.
2. Extract per-artifact `META-INF/NOTICE`, license files, and native notices before shading merges files with the same path.
3. Regenerate and check `tool/THIRD_PARTY_NOTICES.txt`; verify the CDDL and EPL source URLs remain available without authentication.
4. Compare the final JAR's native payload list with the reviewed candidate, including the IFED server bridges and compiler native libraries.
5. Package the archive with `script/release/package-cli.sh`, compare its notice with the reviewed file, and run `script/release/check-cli.py` before uploading either asset.

Do not substitute a fixture notice file for the release notice file. `package-cli.sh` only checks that a nonempty notice is present; it does not prove license completeness.
