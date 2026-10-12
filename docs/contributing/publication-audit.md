# Publication safety audit

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / Publication audit

This audit covers the current tracked tree and all reachable Git history as of 2026-10-12. It records paths and categories, never credential values. The repository must remain private until the findings are resolved and the scan is repeated against the intended public history.

## Repeat the scan

Install Gitleaks v8.30.1 or newer, then run:

```bash
./script/ci/audit-publication.sh
```

For organization-specific domains, project IDs, registries, and environment names, put one search regular expression per line in a file outside the repository and run:

```bash
IFED_PRIVATE_MARKERS_FILE=/path/to/private-markers.txt ./script/ci/audit-publication.sh
```

The script scans every reachable commit for secrets and records paths matching private markers in both the current index and history. It writes reports under a permission-restricted temporary directory and exits nonzero when it finds anything. Treat the JSON report as sensitive even when values are redacted. Never commit the report or marker file.

## Findings and disposition

The full-history Gitleaks run found 15 matches across 10 commits: 8 private-key matches and 7 API-key-style matches. The organization-marker scan identified 123 current tracked paths and 192 historical paths, with overlap between marker categories. These are findings to resolve, not confirmed active credentials.

The project owner confirmed that the committed Temporal development certificates and GCS emulator identity were never manually reused by a real deployment. Staging and production use separate certificate paths. Those development keys still need removal from the public Git history, but no deployment rotation is required for them.

| Category | Representative paths | Disposition |
|---|---|---|
| Tracked private keys and certificates | `temporal/certs/`, `artifactStorage/gcp/client/src/main/resources/gcs-emulator-service-account.json` | Replace with generated development or emulator fixtures; determine whether any key was trusted outside tests; rotate trusted material and remove it from the public history. Track in #424 and #425. |
| Embedded auth credentials and identifiers | Historical `tool/src/main/kotlin/Authenticator.kt`, `auth/forward/config.docker.env`, and `auth/config.docker.env` | The CLI now discovers a dedicated device-flow client from its selected server, and Compose generates a local forwarder secret. Provision the hosted discovery settings through private deployment configuration, review token validity, then sanitize the public history. The Python SDK reads the CLI credential cache and does not embed the OAuth client. Track in #424 and #425. |
| Private package and artifact registries | `settings.gradle.kts`, `buildSrc/`, Python project files, Docker builds, installer and update scripts | Replace with public or configurable sources and verify a clean build. Track in #427–#431. |
| Hosted environment targets and cloud IDs | CLI/SDK server aliases, `*/helm/defaults.yaml`, `*/stgn/`, `*/prod/`, `infra/`, deployment docs | Remove default hosted targets; parameterize generic charts and move private deployment values out of the public Git tree. Track in #426, #432, and #441–#443. |
| Employee-specific authentication | `auth/apikey/`, `auth/bearer/`, gateway configuration and auth docs | Define provider-neutral user and agent authentication before public production deployment. Track in #440. |
| Internal release pipelines | `.github/workflows/cd.yaml`, private publication and promotion scripts | Replace with public artifact publishing; keep JetBrains deployment values in existing private CI/configuration systems without creating another source repository. Track in #426, #430, and #436. |
| Historical-only paths | Former `auth/`, `deploy/infra/`, and retired example and release files | Include in history remediation even when absent from the current tree. Track in #425. |

The `org.jetbrains.ifed` source namespace and proper copyright attribution are not runtime bindings. Their compatibility and ownership implications are handled by the [release contract](open-source-release-contract.md).

## Publication gate

Before changing this repository's visibility, review the final candidate tree and its publishable history; run the secret and private-marker scans again; confirm rotation decisions; and verify that no live service, installer, or build step depends on a private endpoint. Keep the same repository, issue history, and pull requests throughout the migration.
