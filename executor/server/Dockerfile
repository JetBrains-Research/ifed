# check=skip=FromPlatformFlagConstDisallowed
# `local` builds the ifed ABI from this checkout, for a release that is not published yet.
ARG IFED_WHEELS=none

FROM --platform=linux/amd64 alpine:3 AS seccomp-x86-amd64
RUN apk add --no-cache gcc musl-dev linux-headers
RUN apk list --installed musl | grep -Eq '^musl-1\.2\.6-r3 '
COPY engine/sandbox/isolation/linux/src/main/c/seccomp-exec.c /src/seccomp-exec.c
RUN cc -O2 -static -o /seccomp-exec-x86_64 /src/seccomp-exec.c

# empty placeholder; an arm64 image never loads the x86_64 lib
FROM alpine:3 AS seccomp-x86-arm64
RUN : > /seccomp-exec-x86_64

FROM seccomp-x86-${TARGETARCH} AS seccomp-x86

FROM --platform=linux/arm64 alpine:3 AS seccomp-arm-arm64
RUN apk add --no-cache gcc musl-dev linux-headers
COPY engine/sandbox/isolation/linux/src/main/c/seccomp-exec.c /src/seccomp-exec.c
RUN cc -O2 -static -o /seccomp-exec-aarch64 /src/seccomp-exec.c

# empty placeholder; an amd64 image never loads the aarch64 lib
FROM alpine:3 AS seccomp-arm-amd64
RUN : > /seccomp-exec-aarch64

FROM seccomp-arm-${TARGETARCH} AS seccomp-arm

FROM --platform=linux/amd64 alpine:3 AS seccomp-lock-x86-amd64
RUN apk add --no-cache gcc musl-dev linux-headers openjdk17-jdk
COPY engine/sandbox/isolation/linux/src/main/c/seccomp-lock.c /src/seccomp-lock.c
RUN cc -O2 -shared -fPIC -nostdlib \
    -I/usr/lib/jvm/java-17-openjdk/include \
    -I/usr/lib/jvm/java-17-openjdk/include/linux \
    -o /libseccomp_lock-x86_64.so /src/seccomp-lock.c

# empty placeholder; an arm64 image never loads the x86_64 lib
FROM alpine:3 AS seccomp-lock-x86-arm64
RUN : > /libseccomp_lock-x86_64.so

FROM seccomp-lock-x86-${TARGETARCH} AS seccomp-lock-x86

FROM --platform=linux/arm64 alpine:3 AS seccomp-lock-arm-arm64
RUN apk add --no-cache gcc musl-dev linux-headers openjdk17-jdk
COPY engine/sandbox/isolation/linux/src/main/c/seccomp-lock.c /src/seccomp-lock.c
RUN cc -O2 -shared -fPIC -nostdlib \
    -I/usr/lib/jvm/java-17-openjdk/include \
    -I/usr/lib/jvm/java-17-openjdk/include/linux \
    -o /libseccomp_lock-aarch64.so /src/seccomp-lock.c

# empty placeholder; an amd64 image never loads the aarch64 lib
FROM alpine:3 AS seccomp-lock-arm-amd64
RUN : > /libseccomp_lock-aarch64.so

FROM seccomp-lock-arm-${TARGETARCH} AS seccomp-lock-arm

FROM --platform=linux/amd64 ubuntu:noble AS bridge-x86-amd64
COPY script/native/compile-python-bridge.sh /build-scripts/compile-python-bridge.sh
RUN sh /build-scripts/compile-python-bridge.sh install
COPY engine/pytorch/server/src/main/cpp /src
RUN sh /build-scripts/compile-python-bridge.sh compile /src jni_bridge.cpp /libpytorch_bridge-linux-x86_64.so

# empty placeholder; an arm64 image never loads the x86_64 lib
FROM ubuntu:noble AS bridge-x86-arm64
RUN : > /libpytorch_bridge-linux-x86_64.so

FROM bridge-x86-${TARGETARCH} AS bridge-x86

FROM --platform=linux/arm64 ubuntu:noble AS bridge-arm-arm64
COPY script/native/compile-python-bridge.sh /build-scripts/compile-python-bridge.sh
RUN sh /build-scripts/compile-python-bridge.sh install
COPY engine/pytorch/server/src/main/cpp /src
RUN sh /build-scripts/compile-python-bridge.sh compile /src jni_bridge.cpp /libpytorch_bridge-linux-aarch64.so

# empty placeholder; an amd64 image never loads the aarch64 lib
FROM ubuntu:noble AS bridge-arm-amd64
RUN : > /libpytorch_bridge-linux-aarch64.so

FROM bridge-arm-${TARGETARCH} AS bridge-arm

FROM alpine:3 AS wheels-none
RUN mkdir -p /wheels

FROM ghcr.io/astral-sh/uv:0.11.31-python3.13-trixie-slim AS wheels-local
COPY engine/pytorch/python /src
RUN --mount=type=cache,target=/root/.cache/uv,id=uv-cache-executor-wheels \
    uv build /src/abi/server --out-dir /wheels

FROM alpine:3 AS wheels-candidate
COPY --from=candidatewheels /ifed_server_abi-*-py3-none-any.whl /wheels/

FROM wheels-${IFED_WHEELS} AS wheels

FROM gradle:9.1.0-jdk17 AS build
WORKDIR /workspace
COPY . .
COPY --from=seccomp-x86 /seccomp-exec-x86_64 engine/sandbox/isolation/linux/build/generated-resources/seccomp-exec-x86_64
COPY --from=seccomp-arm /seccomp-exec-aarch64 engine/sandbox/isolation/linux/build/generated-resources/seccomp-exec-aarch64
COPY --from=seccomp-lock-x86 /libseccomp_lock-x86_64.so engine/sandbox/isolation/linux/build/generated-resources/libseccomp_lock-x86_64.so
COPY --from=seccomp-lock-arm /libseccomp_lock-aarch64.so engine/sandbox/isolation/linux/build/generated-resources/libseccomp_lock-aarch64.so
COPY --from=bridge-x86 /libpytorch_bridge-linux-x86_64.so engine/pytorch/server/build/generated-resources/libpytorch_bridge-linux-x86_64.so
COPY --from=bridge-arm /libpytorch_bridge-linux-aarch64.so engine/pytorch/server/build/generated-resources/libpytorch_bridge-linux-aarch64.so
RUN --mount=type=cache,id=gradle-executor,target=/root/.gradle,sharing=locked \
    gradle -I script/release/executor-inventory.init.gradle \
      :executor:server:writeExecutorRuntimeInventory :executor:server:shadowJar \
      --no-daemon --no-configuration-cache \
      -x compileSeccomp_x86_64 -x compileSeccomp_aarch64 \
      -x compileSeccompLock_x86_64 -x compileSeccompLock_aarch64 \
      -x compileServerBridge_linux_x86_64 -x compileServerBridge_linux_aarch64 \
      -x compileServerBridge_osx_aarch64 && \
    python3 script/release/check_executor_inventory.py && \
    python3 script/release/collect_executor_embedded_notices.py --check && \
    python3 script/release/check_executor_sources.py

FROM eclipse-temurin:21-jre-noble AS python-runtime
ARG IFED_WHEELS
COPY --from=ghcr.io/astral-sh/uv:0.11.31 /uv /uvx /bin/
# The lockfile pins the public executor Python environment.
COPY engine/pytorch/server/src/main/resources/pyproject.toml /tmp/pyproject.toml
COPY executor/server/executor-python.lock /tmp/uv.lock
COPY script/release/check_executor_python_inventory.py /tmp/check_executor_python_inventory.py
COPY executor/server/licenses/executor-python-inventory.json /tmp/executor-python-inventory.json
# find-links is additive, so the default empty directory falls through to the index.
COPY --from=wheels /wheels /wheels
# Provision the reviewed Python 3.13.14 runtime.
RUN --mount=type=cache,target=/root/.cache/uv,id=uv-cache-executor \
    export UV_FIND_LINKS=/wheels UV_PROJECT_ENVIRONMENT=/opt/pytorch-venv \
      UV_PYTHON_INSTALL_DIR=/opt/python && \
    if [ "$IFED_WHEELS" = none ]; then \
      uv sync --project /tmp --python 3.13.14 --managed-python --locked; \
    else \
      rm /tmp/uv.lock && uv sync --project /tmp --python 3.13.14 --managed-python; \
    fi && \
    if [ "$IFED_WHEELS" = none ]; then \
      /opt/pytorch-venv/bin/python /tmp/check_executor_python_inventory.py \
        /tmp/executor-python-inventory.json; \
    else \
      /opt/pytorch-venv/bin/python /tmp/check_executor_python_inventory.py \
        /tmp/executor-python-inventory.json --snapshot \
        > /tmp/executor-python-inventory.json; \
    fi && \
    chmod -R a+rX /opt/pytorch-venv /opt/python && \
    rm /tmp/pyproject.toml /tmp/check_executor_python_inventory.py

FROM eclipse-temurin:21-jre-noble AS runtime
ENV PORT=8000
EXPOSE 8000
RUN apt-get update && apt-get install -y --no-install-recommends \
    tini util-linux iproute2 && \
    rm -rf /var/lib/apt/lists/*
COPY --from=python-runtime /opt/pytorch-venv /opt/pytorch-venv
COPY --from=python-runtime /opt/python /opt/python
ENV IFED_PYTORCH_VENV_DIR=/opt/pytorch-venv
WORKDIR /app
COPY --from=build /workspace/executor/server/build/libs/*-all.jar /app/app.jar
COPY executor/server/entrypoint.sh /app/entrypoint.sh
COPY LICENSE /app/LICENSE
COPY executor/server/THIRD_PARTY_NOTICES.txt /app/THIRD_PARTY_NOTICES.txt
COPY executor/server/licenses/ /app/licenses/
COPY --from=python-runtime /tmp/executor-python-inventory.json /app/licenses/executor-python-inventory.json
COPY --from=python-runtime /tmp/uv.lock /app/licenses/executor-uv.lock
RUN chmod +x /app/entrypoint.sh
ENTRYPOINT [ "/usr/bin/tini", "--", "/app/entrypoint.sh" ]
CMD ["java", "-jar", "/app/app.jar"]
