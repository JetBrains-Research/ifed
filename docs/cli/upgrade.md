# `ifed upgrade`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / upgrade

The CLI ships as `tool-v<version>` GitHub Releases. `stgn` selects the newest release, including prereleases; `stable` selects the newest promoted full release. Both channels use the same archive and checksum when a build is promoted.

## Install

```bash
curl -fsSL https://raw.githubusercontent.com/JetBrains-Research/ifed/main/tool/install.sh | sh
```

Set `IFED_CHANNEL=stgn` to opt into prereleases, or `IFED_VERSION=<version>` to pin a release. A pinned release must be eligible for the selected channel.

```bash
curl -fsSL https://raw.githubusercontent.com/JetBrains-Research/ifed/main/tool/install.sh | IFED_CHANNEL=stgn sh
```

While this repository is private, first run `gh auth login` with an account that can read it. Fetch the installer through the authenticated GitHub API:

```bash
gh api -H 'Accept: application/vnd.github.raw' repos/JetBrains-Research/ifed/contents/tool/install.sh > ifed-install.sh
IFED_CHANNEL=stgn sh ifed-install.sh
```

The installer tries anonymous GitHub access first and uses `gh` credentials when the repository is private. Once the repository is public, `gh` is optional. It requires Python 3, Java 17 or newer, `curl` or `wget`, `tar`, and `sha256sum` or `shasum`.

Local PyTorch simulation fetches the matching CPU native bridge from the `native-bridge-v<version>` GitHub Release on first use and caches it under `~/.ifed/pytorch/dependencies`. While the repository is private, this also requires `gh auth login` and repository access. `IFED_BRIDGE_PATH` selects a local build, and `IFED_DEPS_BASE_DIR` selects a local dependency repository.

## Upgrade

```bash
ifed upgrade
ifed upgrade --channel stgn
ifed upgrade --channel stable
ifed upgrade --version 261016.a1b2c3d4
ifed upgrade --force
```

The selected channel is saved at `~/.ifed/channel`; `stable` is the default. `--version` pins a version and disables automatic update checks until an unpinned upgrade. Version history is recorded at `~/.ifed/version_history`. Before the repository opens, `ifed upgrade` also needs `gh auth login` and repository access.

Archives are named `ifed-<version>.tar.gz`, with a matching `.sha256` asset. Install and upgrade verify the checksum before extraction. The version uses `YYMMDD.hash`, where `hash` is the first eight SHA-256 hex characters of the CLI JAR.

For a mirror or local test fixture, use `IFED_RELEASE_REPOSITORY`, `IFED_RELEASES_API_URL`, and `IFED_RELEASE_DOWNLOAD_BASE`.

## See also

- [Tool releases](../deploy/tool-channel.md) — publication and promotion.
- [Quickstart](../tasks/quickstart.md) — first local run.
