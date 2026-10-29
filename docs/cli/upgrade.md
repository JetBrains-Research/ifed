# `ifed upgrade`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / upgrade

The CLI is distributed as versioned archives attached to GitHub Releases tagged `tool-v<version>`. Install and upgrade select the newest published tool release, skipping unrelated releases.

## Install

```bash
curl -fsSL https://raw.githubusercontent.com/JetBrains-Research/ifed/main/tool/install.sh | sh
```

To install a specific version:

```bash
curl -fsSL https://raw.githubusercontent.com/JetBrains-Research/ifed/main/tool/install.sh | IFED_VERSION=261016.a1b2c3d4 sh
```

The script needs Java 17 or newer, `curl` or `wget`, `tar`, and `sha256sum` or `shasum`. It verifies the exact archive name and SHA-256 before extracting.

## Upgrade

```bash
ifed upgrade
ifed upgrade --version 261016.a1b2c3d4
ifed upgrade --force
```

`--version` pins a version and disables automatic update checks. Running `ifed upgrade` without it re-enables update checks. `--force` reinstalls the selected version even when it is already installed. Version history is recorded at `~/.ifed/version_history`.

Versions use `YYMMDD.hash` format: the build date followed by the first eight SHA-256 hex characters of the CLI JAR. Archives use `ifed-<version>.tar.gz`, accompanied by `ifed-<version>.tar.gz.sha256` in the same release.

For a mirror or local test fixture, set `IFED_RELEASES_API_URL` and `IFED_RELEASE_DOWNLOAD_BASE` to the release API and asset download base URLs.

## See also

- [Tool releases](../deploy/tool-channel.md) — archive and release layout.
- [Quickstart](../tasks/quickstart.md) — first-run install and scaffold.
