# API gateway upstream image review

IFED uses the official Traefik image for the public API gateway. The pinned Linux x86_64 image is recorded in [`api-gate/upstream-image.json`](../../api-gate/upstream-image.json). The image is pulled directly from Docker Hub; IFED does not rebuild or republish it.

The inspected `v3.6.13` image contains Traefik 3.6.13 and Alpine 3.23.4. Traefik's [license at the release tag](https://github.com/traefik/traefik/blob/v3.6.13/LICENSE.md) is MIT. Alpine packages retain their upstream licenses and are distributed by the official image publisher. The anonymous pull check verifies the recorded digest, Linux x86_64 architecture, binary version, and absence of `/etc/traefik/dynamic.yml`.

The existing IFED Dockerfile adds `tini` and copies `api-gate/routing.yml`. The image entrypoint runs Traefik directly, so `tini` is unused. The routing file contains hosted authentication assumptions and is excluded from the upstream image. Deployments must provide their own routing configuration. The existing hosted build remains in place until its routing configuration is moved to the private deployment overlay.

The official image defaults to root. The gateway chart accepts `containerSecurityContext` so hosted deployments can retain the current non-root runtime. Its access-log file must also be directed to a writable path such as `/dev/stdout` when using an unmodified upstream image.

Run `bash script/release/verify-api-gate-upstream.sh` after changing the pinned image. Recheck the upstream license and image contents when changing the Traefik version or digest.
