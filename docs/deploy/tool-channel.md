# Tool releases

[IFED](../../README.md) / [Docs](../README.md) / [Deploy](README.md) / Tool releases

The public CLI release contract uses GitHub Releases in `JetBrains-Research/ifed`:

| Item | Name |
|------|------|
| Release tag | `tool-v<version>` |
| Archive asset | `ifed-<version>.tar.gz` |
| Checksum asset | `ifed-<version>.tar.gz.sha256` |

The version is `YYMMDD.hash`, where `hash` is the first eight SHA-256 hex characters of the shaded CLI JAR. `script/release/package-cli.sh` creates the archive and checksum; `script/release/check-cli.py` validates the release candidate. The checksum file contains exactly `<64 lowercase hex characters>  ifed-<version>.tar.gz` followed by a newline.

The installer and `ifed upgrade` query the GitHub Releases API, select the first published release whose tag matches `tool-v<version>`, and download the two assets from that release. They verify the checksum before extraction. Pinned installs use the same asset names under the explicit release tag.

Publication automation and the move from the existing internal delivery workflow are tracked in [open-source artifact publication](https://github.com/JetBrains-Research/ifed/issues/430). Until that work publishes the first tool release, the public installer has no archive to fetch.

## See also

- [CLI: upgrade](../cli/upgrade.md) — user-facing install and upgrade.
- [Build](../dev/build.md) — building the tool.
