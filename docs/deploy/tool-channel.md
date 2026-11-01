# Tool releases

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Tool releases

The CLI release contract uses GitHub Releases in `JetBrains-Research/ifed`:

| Item | Name |
|------|------|
| Release tag | `tool-v<version>` |
| Archive asset | `ifed-<version>.tar.gz` |
| Checksum asset | `ifed-<version>.tar.gz.sha256` |

`script/release/package-cli.sh` assembles one archive with both server bridges, reviewed notices, and a checksum. `script/release/check-cli.py` checks the archive, its checksum, and its JAR for private endpoints. The manual [Release CLI workflow](../../.github/workflows/release-cli.yaml) creates a prerelease from `main` after Linux and macOS smoke checks.

| Channel | Selection |
|---------|-----------|
| `stgn` | Newest published `tool-v*` release, including prereleases |
| `stable` | Newest published `tool-v*` full release |

After staging verification, promote the **same** release by changing its prerelease flag to false. Promotion does not rebuild or replace assets. The installer and `ifed upgrade` use the GitHub Releases API and verify the archive checksum before extraction. An explicit version must be eligible for the selected channel.

The `stable` channel follows the newest full release in GitHub's release list. To roll back, demote any newer full release to a prerelease before promoting the chosen version.

While the repository is private, downloaders use `gh` credentials from an account with read access. After it opens, anonymous GitHub requests work. The retired internal CLI channel is read-only; hosted service deployments remain in `ifed-private`.

## See also

- [CLI: upgrade](../cli/upgrade.md) — user-facing install and upgrade.
- [CLI release](../contributing/cli-release.md) — candidate verification and publication.
