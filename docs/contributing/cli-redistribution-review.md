# CLI redistribution review

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / CLI redistribution review

This review tracks the exact dependencies resolved for `:tool:runtimeClasspath` on 2026-10-18. The [inventory](cli-license-inventory.json) records 283 distinct third-party Maven coordinates, their declared license terms, and the Maven POM or source file used as evidence. Six platform variants resolved under duplicate coordinates and are listed once. CI runs `./gradlew --init-script script/release/cli-inventory.init.gradle :tool:writeThirdPartyRuntimeInventory` and `script/release/check_cli_inventory.py` to reject changed dependencies until the inventory is reviewed again. The [primary-source review](cli-license-primary-sources.md) covers the redistribution terms requiring a release decision. The inventory is evidence for notice preparation; it is not a redistribution approval.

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

The runtime inventory includes many server-side libraries because the CLI embeds local simulation services. The [embedded license and notice texts](cli-embedded-notices.txt) preserve the texts found in the resolved binary JARs before shading; many dependencies provide no such file. The planned release JAR must include macOS and Linux PyTorch server bridges. It also contains Linux seccomp binaries and native binaries from Netty, JNA, Snappy, Jansi, and Kotlin compiler dependencies. These are not fully described by Maven POM metadata alone.

## Before the first GitHub Release

1. Compare the inventory with the final shaded JAR and regenerate it if dependencies change.
2. Extract per-artifact `META-INF/NOTICE`, license files, and native notices before shading merges files with the same path.
3. Bundle full required license texts, copyright attributions, and the covered-source location for CDDL components in `THIRD_PARTY_NOTICES.txt`.
4. Review the exact macOS and Linux native payloads, including the IFED server bridge and bundled compiler native libraries.
5. Package the archive with `script/release/package-cli.sh` and run `script/release/check-cli.py` before uploading either asset.

Do not substitute a fixture notice file for the release notice file. `package-cli.sh` only checks that a nonempty notice is present; it does not prove license completeness.
