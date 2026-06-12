FROM ubuntu:24.04

# Non-root numeric USER (the common-utils `dev` user, uid pinned to 1001) — required
# by k8s/Kyverno; the devcontainer build restores it as the final image USER.
USER 1001
