# Contributing

[IFED](../../README.md) / [Docs](../README.md) / Contributing

Day-to-day workflow for IFED contributors.

The [open source release contract](open-source-release-contract.md) defines the publication milestones, artifact locations, and initial support boundary.
The [redistribution review](redistribution-review.md) lists bundled third-party components that need license and notice checks before public release.
The [JVM agent SDK review](agent-sdk-redistribution-review.md) records the SDK and embedded worker notice checks for Maven Central preparation.
The [Maven Central SDK guide](agent-sdk-maven-central.md) describes candidate validation and the first-upload prerequisites.
The [Python publishing guide](python-publishing.md) records PyPI Trusted Publisher setup and the release workflow.
The [CLI release guide](cli-release.md) describes candidate checks and GitHub Release publication.
The [native bridge candidate guide](native-bridge-candidate.md) records the archive checks and remaining redistribution review.
The [publication safety audit](publication-audit.md) records private bindings and the full-history scan required before changing repository visibility.

## Branch, build, test, PR

1. **Branch** off `main`:

   ```bash
   git checkout -b my-feature
   ```

2. **Build** what you touched:

   ```bash
   ./gradlew build -x test
   ```

   For the tool fat JAR:

   ```bash
   ./gradlew :tool:shadowJar
   ```

   See [build](../dev/build.md) for full commands.

3. **Test** at the right layer:

   ```bash
   ./gradlew :module:test
   ./gradlew test                  # everything but Docker + slow CLI
   ./test.sh --huge                # Docker tests + Python SDK + examples
   ```

   Prefer unit + tool tests over driver E2E. See [testing](../dev/testing.md).

4. **PR** when green. Match commit message style of recent commits (`git log -10 --oneline`).

## Conventions

Read these once:

- [Module conventions](../dev/module-conventions.md) — tree layout, package naming, Gradle convention plugin, `@NoArg`, environment configuration.
- [Build](../dev/build.md) — Gradle commands and IntelliJ run configs.
- [Ports](../dev/ports.md) — port plan across docker / dev / k8s.
- [Testing](../dev/testing.md) — unit, integration, performance.

## Architecture context

Read at least:

- [Concepts](../concepts.md) — federated lifecycle.
- [Architecture](../dev/architecture.md) — services and tree.
- [Workflows](../dev/workflows.md) — Temporal hierarchy.

When touching specific subsystems, also read their dev page (engine factories, sandbox, error reporting, etc.).

## Tips

- **Don't ship without `./gradlew test`** — even when CI runs the same.
- **Document task-writer-visible changes** in `docs/tasks/` and dev-visible changes in `docs/dev/`.
- **Examples are runnable docs** — keep them in sync with the engine. If you change the API, update the relevant example READMEs and code.

## See also

- [Tech debt](../dev/tech-debt.md) — open work to pick up.
- [Architecture](../dev/architecture.md) — service-level overview.
