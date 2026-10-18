# Tool channel

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Tool channel

The `ifed` CLI publishes to JetBrains Space packages under [`fed/fedor/ifed/tool/{channel}/{version}/`](https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/).

## Deploy

```bash
# Staging channel (default)
./tool/deploy.sh

# Custom channel (e.g., beta)
./tool/deploy.sh beta

# Production: promote the build stgn already verified
./tool/deploy.sh stable --version 260320.a1b2c3d4
```

`usage: ./tool/deploy.sh [channel] [--no-deps] [--version <v>]`

For every channel but `stable` the script:

1. Deploys the native deps for both platforms, so `bridge-version.txt` is current.
2. Downloads the Gradle wrapper jar if missing.
3. Builds the tool package (`./gradlew :tool:shadowJar`) and derives the version from the JAR hash.
4. Uploads the tarball + `install.sh` to `.../tool/{channel}/{version}/`.
5. Updates `latest.txt` in the channel to point to the new version.

`stable` promotes instead of building: it runs `script/common/promote-deps.sh`, downloads
`stgn/<version>/ifed.tar.gz`, checks the JAR hashes to the version it is named after, and
republishes that exact tarball. Shadow JARs are not byte-reproducible, so rebuilding for prod
would ship something stgn never verified — hence `--version` is required, and it is read by name
rather than through the mutable `latest.txt`. To find the version stgn carries:

```bash
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stgn/latest.txt
```

`--no-deps` (or `IFED_SKIP_DEPS=1`) skips step 1. CD sets it because the bridge is published by
dedicated per-platform jobs — a Linux runner cannot build the macOS one.

## Versioning

Versions use `YYMMDD.hash` format (e.g., `260320.a1b2c3d4`):

- `YYMMDD` — date of build.
- `hash` — first 8 hex chars of SHA-256 of the JAR.

The public release candidate uses `script/release/package-cli.sh` to add the macOS arm64 and Linux x86_64 server bridges to one JAR. Its version hash covers that assembled JAR. `script/release/check-cli.py` checks both bridges and the archive checksum before publication.

## Channels

| Channel  | Convention                                          |
|----------|-----------------------------------------------------|
| `stgn`   | The deploy default; what `verify-stgn` runs against.  |
| `stable` | Production. The channel users get with the install one-liner. |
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
