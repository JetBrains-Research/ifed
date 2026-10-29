# Public release manifest

The release manifest identifies the exact public artifacts for one IFED source commit. A private deployment selects a manifest by its SHA-256 digest. It verifies that digest before reading artifact locations, then uses file checksums and OCI image digests to pin the payloads. A release can be selected again for rollback.

`script/release/manifest.py` creates schema version 1 from a JSON artifact specification:

```json
{
  "files": [
    {
      "name": "cli",
      "version": "260101.12345678",
      "path": "dist/ifed-260101.12345678.tar.gz",
      "url": "https://github.com/JetBrains-Research/ifed/releases/download/tool-v260101.12345678/ifed-260101.12345678.tar.gz"
    }
  ],
  "images": [
    {
      "name": "driver",
      "version": "260101.12345678",
      "ref": "ghcr.io/jetbrains-research/ifed-driver@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    }
  ]
}
```

```bash
python3 script/release/manifest.py create artifacts.json \
  --release release-v1 --source-commit "$(git rev-parse HEAD)" \
  --output release-manifest.json
python3 script/release/manifest.py verify release-manifest.json \
  --sha256 <digest-printed-by-create>
```

The creator calculates each file's checksum and size from the bytes to be uploaded. IFED service images use GHCR digests. The `api-gate` entry may instead use the official `docker.io/library/traefik` image at a digest; the reviewed version and digest are in [`api-gate/upstream-image.json`](../../api-gate/upstream-image.json). Tags and other external images are rejected. The manifest is deterministic for the same input bytes. The release workflow must publish the manifest and record its digest after every listed artifact is publicly available. A consumer must verify the supplied manifest digest and each selected artifact before deployment.

## Public pilot manifests

Pilot manifests are published as OCI artifacts in the corresponding public service image package. This makes them anonymously readable while the source repository and its GitHub Release assets remain internal. The private GitHub Release asset continues to serve existing deployment consumers.

| Pilot release | Public manifest tag |
|---|---|
| `driver-pilot-vN` | `ghcr.io/jetbrains-research/ifed-driver:manifest-driver-pilot-vN` |
| `assigner-pilot-vN` | `ghcr.io/jetbrains-research/ifed-assigner:manifest-assigner-pilot-vN` |
| `executor-pilot-vN` | `ghcr.io/jetbrains-research/ifed-executor:manifest-executor-pilot-vN` |

Install [ORAS](https://oras.land/docs/installation/) and fetch a pilot manifest by release tag:

```bash
oras pull ghcr.io/jetbrains-research/ifed-assigner:manifest-assigner-pilot-v1 --output ifed-release
sha256sum ifed-release/release-manifest.json
```

For the executor pilot, use `ghcr.io/jetbrains-research/ifed-executor:manifest-executor-pilot-v1` with the same commands after its release run succeeds.

Compare the file SHA-256 with the value recorded for that release. Pin the OCI artifact by the digest returned by `oras resolve` when automating downloads. The pilot workflows publish and anonymously pull the OCI artifact before creating the GitHub Release; `publish-public-pilot-manifest.yaml` backfills existing pilot releases after verifying their original asset checksum and source commit.

The executor pilot uses `prepare-executor-pilot-image.yaml` to build, inspect, and push one Linux x86_64 image with a unique build tag. Its run summary records the immutable digest. `release-executor-pilot.yaml` takes that digest, verifies the same image without rebuilding, requires anonymous access, and then publishes the manifest and prerelease. If the first push creates a private GHCR package, make the package public before dispatching the release workflow with the recorded digest.

The format allows the release workflow to add CLI, wheel, Maven, native bridge, and service image entries as those public publication jobs become available. The publication workflow and complete artifact set are tracked in [#430](https://github.com/JetBrains-Research/ifed/issues/430); the private consumer is tracked in [#454](https://github.com/JetBrains-Research/ifed/issues/454).

Service Helm charts accept `image.repository` plus either `image.tag` or a 64-character `image.digest`. When both are set, the digest takes precedence and the rendered image is `repository@sha256:digest`. This lets the private deployment use the exact image reference recorded in the manifest. The API gateway's upstream image has no IFED routes; set `routing.existingConfigMap` to mount a ConfigMap with a `dynamic.yml` key. Removing the remaining cloud-specific chart defaults is tracked in [#441](https://github.com/JetBrains-Research/ifed/issues/441).
