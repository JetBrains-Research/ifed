FROM ubuntu:24.04

# Run as the non-root `dev` user the common-utils feature creates (uid pinned to
# 1001 in devcontainer.json). The devcontainer build restores this base USER as
# the final image USER, so the published image is non-root by default — required
# by k8s/Kyverno (require-run-as-nonroot) and it keeps toolchains writable.
#
# Bare uid (not "1001:1001"): with dev's passwd entry this resolves to gid 1001
# AND loads dev's supplementary groups; specifying "uid:gid" would drop them.
USER 1001
