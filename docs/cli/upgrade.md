# `ifed upgrade`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / upgrade

The `ifed` tool ships through a versioned channel-based delivery system at `https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/`.

## Install

```bash
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stable/install.sh | sh
```

To install from a specific channel:

```bash
IFED_CHANNEL=beta curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/beta/install.sh | sh
```

## Upgrade

To upgrade to the latest in the current channel:

```bash
ifed upgrade
```

To upgrade from a specific channel:

```bash
ifed upgrade --channel beta
```

To install a specific version (disables automatic update checks):

```bash
ifed upgrade --version 260320.a1b2c3d4
```

To re-enable automatic update checks, upgrade without `--version`:

```bash
ifed upgrade
```

To force a reinstall (even if already on the target version):

```bash
ifed upgrade --force
```

## Flags

| Option              | Description                                          |
|---------------------|------------------------------------------------------|
| `--version, -V`     | Install a specific version (disables update checks). |
| `--channel, -c`     | Channel to upgrade from (default `stable`).          |
| `--force, -f`       | Force reinstall even if on target version.           |

## Update checks

The tool automatically checks for updates on each run and notifies if a newer version is available. Pinning a specific version via `--version` disables these checks until you `ifed upgrade` without `--version`.

Version history is recorded at `~/.ifed/version_history`.

Versions use `YYMMDD.hash` format (e.g., `260320.a1b2c3d4`) — date of build + 8-char SHA256 of the JAR.

## See also

- [Tool channel deploy](../deploy/tool-channel.md) — how versions are published.
- [Quickstart](../tasks/quickstart.md) — first-run install + scaffold.
