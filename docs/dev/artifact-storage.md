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

Checksums are validated on read. Mismatches throw `ChecksumMismatchException`, which `ErrorClassifier` maps to `CHECKSUM_FAILED`.

## HTTP download timeouts

HTTP downloads allow 30 seconds to connect, 60 seconds to receive response headers,
and 60 seconds for each blocked body read. A body-read timeout closes the response
stream and retries the whole download through the existing three-attempt policy.
The agent reports `ARTIFACT_TIMEOUT`, with retry exhaustion when all attempts fail.
There is no total download-duration limit: successful reads reset the timeout, and
time the caller spends processing data between reads does not consume it.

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

For the HTTP backend, the storage service issues short-lived signed URLs to clients (agents, executors). This avoids piping bytes through service hops while still gating access through one HTTP endpoint.

## See also

- [Architecture](architecture.md) — where storage fits.
- [Error reporting](error-reporting.md) — `CHECKSUM_FAILED` classification.
- [Auth](auth.md) — how the HTTP backend's endpoint is protected.
