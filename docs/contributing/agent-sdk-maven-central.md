# Maven Central agent SDK preparation

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / Maven Central agent SDK

The public JVM artifact is `org.jetbrains.ifed:agent-sdk:<version>`, with the version in [`agent/VERSION`](../../agent/VERSION). The public publication is a shaded SDK JAR, sources JAR, Javadoc JAR, and Maven POM. Its POM lists the 15 Kotlin, coroutines, logging, and JNA libraries omitted from the shaded JAR because IntelliJ supplies them to plugins. They use compile scope because Kotlin types occur in the public SDK API. The existing private publication retains `org.jetbrains.ifed.agent.factory:agent-factory:<version>` and its original POM dependency behavior.

The manual [release workflow](../../.github/workflows/release-agent-sdk-maven.yaml) builds and checks a candidate without credentials when `upload=false`. With `upload=true` on protected main, it signs the four artifacts and uploads a `USER_MANAGED` bundle for Central Portal validation. Portal publication remains a separate manual action.

## Validate a candidate

```bash
./gradlew --init-script script/release/agent-sdk-inventory.init.gradle \
  :agent:factory:writeAgentSdkRuntimeInventory \
  :engine:sandbox:agent:service:writeAgentWorkerRuntimeInventory \
  :agent:factory:generatePomFileForCentralPublication \
  :agent:factory:generatePomFileForIfedPublication \
  :agent:factory:publishCentralPublicationToMavenLocal --no-configuration-cache
./gradlew :agent:factory:generatePomFileForCentralPublication --configuration-cache
python3 script/release/check_agent_sdk_inventory.py
python3 script/release/check_agent_sdk_publication.py
python3 script/release/collect_agent_sdk_embedded_notices.py --check
python3 script/release/render_agent_sdk_notices.py --check
```

The [redistribution review](agent-sdk-redistribution-review.md) records the selected license terms and final JAR inspection. Test the generated publication from a separate Gradle or Maven project using only Maven local and Maven Central as repositories. The smoke test should compile a direct `AgentFactory.create` call and load `AgentFactory`, `AgentConfig`, and `AgentApi` without adding dependencies manually. Check that the generated local publication contains `.jar`, `-sources.jar`, `-javadoc.jar`, and `.pom`, with no `.module` file that could override the POM dependency list.

## Manual workflow

Run the candidate build from the intended commit with `upload=false`. It checks the SDK tests, resolved dependency and notice inventories, Maven POM, artifact contents, and a clean Java consumer. The unsigned candidate is retained as a short-lived Actions artifact.

```bash
gh workflow run release-agent-sdk-maven.yaml --ref main \
  -f version="$(cat agent/VERSION)" -F upload=false
```

For the first Portal upload, obtain publishing access to the `org.jetbrains.ifed` namespace and a Central Portal user token. Configure the `maven-central-agent-sdk` GitHub Environment for protected `main` and require `yuraaka` as reviewer. Store the following in that environment:

| Name | Kind | Value |
|---|---|---|
| `CENTRAL_PORTAL_USERNAME` | Secret | Username from the generated Central Portal user token |
| `CENTRAL_PORTAL_PASSWORD` | Secret | Password from the generated Central Portal user token |
| `CENTRAL_GPG_PRIVATE_KEY_B64` | Secret | Base64 encoding of the approved exported PGP private key |
| `CENTRAL_GPG_PASSPHRASE` | Secret | Passphrase for that key |
| `CENTRAL_GPG_FINGERPRINT` | Variable | Full 40-character fingerprint of that key |

Publish the corresponding public PGP key so Central can verify signatures. The workflow imports the private key into a temporary GPG home, signs the JARs and POM, creates required MD5 and SHA-1 checksums plus SHA-256 checksums, and verifies every signature before upload. The bundle follows the [Portal Maven layout](https://central.sonatype.org/publish/publish-portal-upload/) and uses the [Publisher API](https://central.sonatype.org/publish/publish-portal-api/) with `USER_MANAGED`. It reports the deployment ID and waits for `VALIDATED`; it does not call the Portal publish endpoint.

After a separate upload approval, dispatch the same workflow from main with `upload=true` and the exact version in `agent/VERSION`. The build first checks that Maven Central does not already have the version. Before signing and uploading, the gated job also checks Central Portal for an existing deployment with the same coordinates, including one awaiting publication. Both checks run again immediately before upload. Inspect the validated deployment in Portal, approve its publication separately, then verify installation from Maven Central alone without Maven local or private repositories.

The `publish` Gradle aggregate still targets the existing private repository. Do not use it as a Maven Central release command.
