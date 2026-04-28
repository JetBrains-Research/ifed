# Tool channel

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Tool channel

The `ifed` CLI publishes to JetBrains Space packages under [`fed/fedor/ifed/tool/{channel}/{version}/`](https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/).

## Prerequisites

The repository must have **no uncommitted changes**. The deploy script aborts otherwise.

## Deploy

```bash
# Stable channel (default)
./tool/deploy.sh

# Custom channel (e.g., beta)
./tool/deploy.sh beta
```

The script:

1. Downloads the Gradle wrapper jar if missing.
2. Builds the tool package (`./gradlew :tool:shadowJar`).
3. Uploads the JAR + `install.sh` to `https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/{channel}/{version}/`.
4. Updates `latest.txt` in the channel to point to the new version.

## Versioning

Versions use `YYMMDD.hash` format (e.g., `260320.a1b2c3d4`):

- `YYMMDD` — date of build.
- `hash` — first 8 hex chars of SHA-256 of the JAR.

## Channels

| Channel  | Convention                                          |
|----------|-----------------------------------------------------|
| `stable` | The default channel users get with the install one-liner. |
| `beta`   | Pre-release builds; opt-in via `IFED_CHANNEL=beta`. |
| custom   | Anything you pick — useful for personal builds.     |

Users can install from a specific channel:

```bash
IFED_CHANNEL=beta curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/beta/install.sh | sh
```

Or upgrade to a specific channel:

```bash
ifed upgrade --channel beta
```

## See also

- [CLI: upgrade](../cli/upgrade.md) — user-facing install/upgrade.
- [Build](../dev/build.md) — building the tool.
- [Agent SDK](../dev/agent-sdk.md) — separate Maven publishing for the agent SDK.
