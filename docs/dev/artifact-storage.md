# Artifact storage

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Artifact storage

Artifact storage holds plans, agent states, inter states, and aggregate states across the federated pipeline. Three pluggable backends behind a sealed `ArtifactStorageSpec`.

## Backends

| Backend | Module                                        | Use                                                                |
|---------|-----------------------------------------------|--------------------------------------------------------------------|
| `Gcs`   | [`artifactStorage/gcp/`](../../artifactStorage/gcp/) | Google Cloud Storage. Production deployments.               |
| `Fs`    | [`artifactStorage/factory/`](../../artifactStorage/factory/) | Local filesystem. Tests, `task play`, simulation.    |
| `Http`  | [`artifactStorage/factory/`](../../artifactStorage/factory/) | HTTP API with signed URLs. Used when an external storage service exposes only HTTP. |

`ArtifactStorageSpec` is a sealed Kotlin class with three subclasses (`Gcs`, `Fs`, `Http`). Every service consumer takes the spec, calls `createArtifactStorage(spec)` (in [`artifactStorage/factory/`](../../artifactStorage/factory/)), and gets a backend-agnostic `ArtifactStorage` interface.

## References

Stored artifacts are referenced by:

```kotlin
data class ArtifactReference(
  val path: String,    // backend-relative path
  val checksum: String // SHA-256 of the content
)
```

A reference returned by `readAccess` is a **download capability, not a storable reference**: `GcsBucket` rewrites `path` into an absolute signed URL, while `FileStorage` and `HttpStorage` return it unchanged. It expires, and it cannot be submitted anywhere an API expects a path in the driver's storage — such a path comes only from `write`, or from the driver's `GET /driver/v1/uploads`. The two coincide on `Fs`/`Http` and diverge on GCS, which is why conflating them passes locally and fails on a real deployment.

Checksums are validated on read. Mismatches throw `ChecksumMismatchException`, which `ErrorClassifier` maps to `CHECKSUM_FAILED`.

## Selection

Service config (env or `config.{env-type}.env`) selects the backend:

```bash
IFED_STORAGE_TYPE=gcs|fs|http
IFED_STORAGE_FS_DIR=/path/to/dir          # for fs
IFED_STORAGE_GCS_BUCKET=my-bucket          # for gcs
IFED_STORAGE_HTTP_ENDPOINT=https://...     # for http
```

The CLI sets these automatically for `task run` (simulation: `fs`; remote: `http` against the configured driver endpoint).

## Signed URL pattern

Signing is the `Gcs` backend's job: `GcsBucket.readAccess`/`writeAccess` mint short-lived V4 path-style signed URLs, and its `accessStorage` reports `Http(endpoint)`, so a client (agent, executor, CLI) fetches or `PUT`s that locator over plain HTTP with no credentials of its own. `FileStorage` and `HttpStorage` sign nothing — both implement `readAccess`/`writeAccess` as the identity. This avoids piping bytes through service hops while still gating access through one HTTP endpoint.

## See also

- [Architecture](architecture.md) — where storage fits.
- [Error reporting](error-reporting.md) — `CHECKSUM_FAILED` classification.
- [Auth](auth.md) — how the HTTP backend's endpoint is protected.
