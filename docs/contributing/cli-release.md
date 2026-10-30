# CLI release

[IFED](../../README.md) / [Docs](../README.md) / [Contributing](README.md) / CLI release

The manual [Release CLI workflow](../../.github/workflows/release-cli.yaml) builds the macOS arm64 server bridge and a Linux x86_64 CLI JAR, assembles one archive, verifies its dependency inventory and notices, scans the JAR for private endpoints, and runs the archive on both platforms. Its output is `ifed-<version>.tar.gz` and a matching SHA-256 file. No deployment is involved.

The packager places both server bridges in the CLI JAR and its embedded server sandbox worker JAR. The archive check verifies both copies and scans the server and agent worker contents for private endpoints.

## Candidate

After the public CLI location changes are on a branch, run the workflow on that branch with `publish` left false. Inspect the `cli-release-verified` Actions artifact and both platform jobs. The workflow must reject a JAR containing a private hosted endpoint.

Before the first publication, complete the [redistribution review](cli-redistribution-review.md#before-the-first-github-release), including the final native payload comparison and checks of the covered source URLs. Re-run the candidate on the final source commit if it changes.

## Publication

Once the client changes and review are merged to `main`, dispatch the same workflow on `main` with `publish=true`. The publish job uses the verified archive from that run and creates a `tool-v<version>` prerelease containing the archive and its SHA-256 file. It refuses to reuse an existing tag. Record the run and release URL in [issue #430](https://github.com/JetBrains-Research/ifed/issues/430).

GitHub Releases in an internal repository require repository access. Use `gh auth login` and the [authenticated install path](../cli/upgrade.md#install) before the visibility cutover. Anonymous installation can be verified after the repository opens.

After staging verification, dispatch [Promote CLI](../../.github/workflows/promote-cli.yaml) with the verified version. It rechecks the tagged archive and checksum, then marks the same release as a full release for the `stable` channel. Promotion does not rebuild or replace assets.
