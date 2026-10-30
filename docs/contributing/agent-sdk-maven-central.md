# Maven Central agent SDK preparation

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / Maven Central agent SDK

The public JVM artifact is `org.jetbrains.ifed:agent-sdk:<version>`, with the version in [`agent/VERSION`](../../agent/VERSION). The public publication is a shaded SDK JAR, sources JAR, Javadoc JAR, and Maven POM. Its POM lists the 15 Kotlin, coroutines, logging, and JNA libraries omitted from the shaded JAR because IntelliJ supplies them to plugins. They use compile scope because Kotlin types occur in the public SDK API. The existing private publication retains `org.jetbrains.ifed.agent.factory:agent-factory:<version>` and its original POM dependency behavior.

This branch prepares the artifacts locally. It does not configure a Central upload destination, credentials, signing key, or release workflow.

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

## Before the first upload

1. Obtain Central Portal publishing access to the `org.jetbrains.ifed` namespace under the JetBrains account.
2. Decide the release version and confirm it has not already been published. Maven Central does not permit replacing a released version.
3. Add a release workflow that signs every artifact with an approved PGP key, supplies Central Portal credentials through GitHub secrets, uploads the staged bundle, and checks Central's validation result. Keep these credentials out of the repository.
4. Rebuild from the final signed source commit and rerun the inventory, notice, native payload, and clean-consumer checks. Confirm the exact source JAR links in the notice bundle still work.
5. Upload only after separate release approval, then test resolution from Maven Central without Maven local or private repositories.

The `publish` Gradle aggregate still targets the existing private repository. Do not use it as a Maven Central release command.
