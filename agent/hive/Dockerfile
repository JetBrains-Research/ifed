# check=skip=FromPlatformFlagConstDisallowed
# `seeded` takes the diagnostic plan's agent bridge from bridge-seed, which builds against
# pip torch and so works on linux/arm64, where Gradle has no prebuilt libtorch to build one.
ARG IFED_BRIDGE=none

FROM --platform=linux/amd64 alpine:3 AS seccomp-x86-amd64
RUN apk add --no-cache gcc musl-dev linux-headers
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

FROM alpine:3 AS bridge-none
RUN mkdir -p /bridge/native

FROM alpine:3 AS bridge-seeded
COPY --from=seedbridge /seed/bridge.tar.gz /tmp/bridge.tar.gz
COPY --from=seedbridge /seed/bridge.sha256 /tmp/bridge.sha256
COPY --from=seedbridge /seed/bridge-version.txt /bridge/bridge-version.txt
RUN printf '%s  /tmp/bridge.tar.gz\n' "$(cat /tmp/bridge.sha256)" | sha256sum -c - && \
    mkdir -p /bridge/native && tar -xzf /tmp/bridge.tar.gz -C /bridge/native

FROM alpine:3 AS bridge-published
COPY --from=hivebridge /bridge.tar.gz /tmp/bridge.tar.gz
COPY --from=hivebridge /bridge.sha256 /tmp/bridge.sha256
COPY --from=hivebridge /bridge-version.txt /bridge/bridge-version.txt
RUN printf '%s  /tmp/bridge.tar.gz\n' "$(cat /tmp/bridge.sha256)" | sha256sum -c - && \
    mkdir -p /bridge/native && tar -xzf /tmp/bridge.tar.gz -C /bridge/native

FROM bridge-${IFED_BRIDGE} AS bridge

FROM eclipse-temurin:17-jdk-noble AS build
RUN apt-get update && apt-get install -y --no-install-recommends cmake g++ make python3-pip curl ca-certificates git unzip && rm -rf /var/lib/apt/lists/*
# Rust toolchain — the tokenizers FFI staticlib is built via cargo during the cmake build.
RUN curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal --default-toolchain 1.91.1
ENV PATH="/root/.cargo/bin:${PATH}"
# Keep emulated builds conservative; native CI forwards its job limit.
ARG IFED_CMAKE_JOBS=1
ENV IFED_CMAKE_JOBS=${IFED_CMAKE_JOBS}
# uv provisions the diagnostic compiler environment.
COPY --from=ghcr.io/astral-sh/uv:0.11.31 /uv /uvx /bin/
WORKDIR /workspace
COPY engine/pytorch/python/check_torch_versions.py engine/pytorch/python/check_torch_versions.py
COPY engine/pytorch/python/abi/agent/pyproject.toml engine/pytorch/python/abi/agent/pyproject.toml
COPY engine/pytorch/python/sdk/pyproject.toml engine/pytorch/python/sdk/pyproject.toml
COPY engine/pytorch/server/src/main/resources/pyproject.toml engine/pytorch/server/src/main/resources/pyproject.toml
RUN --mount=type=cache,target=/root/.cache/pip,id=pip-cache \
    TORCH_VERSION="$(python3 engine/pytorch/python/check_torch_versions.py)" && \
    pip install --break-system-packages --extra-index-url https://download.pytorch.org/whl/cpu "torch==$TORCH_VERSION" safetensors numpy packaging
COPY . .
COPY --from=seccomp-x86 /seccomp-exec-x86_64 engine/sandbox/isolation/linux/build/generated-resources/seccomp-exec-x86_64
COPY --from=seccomp-arm /seccomp-exec-aarch64 engine/sandbox/isolation/linux/build/generated-resources/seccomp-exec-aarch64
COPY --from=seccomp-lock-x86 /libseccomp_lock-x86_64.so engine/sandbox/isolation/linux/build/generated-resources/libseccomp_lock-x86_64.so
COPY --from=seccomp-lock-arm /libseccomp_lock-aarch64.so engine/sandbox/isolation/linux/build/generated-resources/libseccomp_lock-aarch64.so
COPY --from=bridge /bridge /opt/prebuilt-bridge
# The diagnostic compiler installs the local SDK against the prepared bridge.
RUN --mount=type=cache,id=gradle-agent-hive,target=/root/.gradle,sharing=locked \
    if [ -f /opt/prebuilt-bridge/bridge-version.txt ]; then \
      export IFED_PREBUILT_NATIVE_DIR=/opt/prebuilt-bridge/native \
        IFED_PREBUILT_NATIVE_VERSION_FILE=/opt/prebuilt-bridge/bridge-version.txt; \
    fi; \
    ./gradlew -I script/release/agent-hive-inventory.init.gradle \
      :agent:hive:writeAgentHiveRuntimeInventory :agent:hive:shadowJar \
      --no-daemon --no-configuration-cache \
      -x compileSeccomp_x86_64 -x compileSeccomp_aarch64 \
      -x compileSeccompLock_x86_64 -x compileSeccompLock_aarch64 && \
    python3 script/release/check_agent_hive_inventory.py && \
    python3 script/release/collect_agent_hive_embedded_notices.py --check && \
    python3 script/release/check_agent_hive_sources.py

FROM eclipse-temurin:21-jre-noble AS runtime
WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends \
    tini util-linux socat iproute2 libgomp1 && rm -rf /var/lib/apt/lists/*

COPY --from=build /workspace/agent/hive/build/libs/*-all.jar /app/app.jar
COPY agent/hive/entrypoint.sh /app/entrypoint.sh
COPY LICENSE /app/LICENSE
COPY agent/hive/THIRD_PARTY_NOTICES.txt /app/THIRD_PARTY_NOTICES.txt
COPY agent/hive/licenses/ /app/licenses/
RUN chmod +x /app/entrypoint.sh

ENTRYPOINT [ "/usr/bin/tini", "--", "/app/entrypoint.sh" ]
CMD ["java", \
    "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED", \
    "--add-exports", "java.base/sun.nio.ch=ALL-UNNAMED", \
    "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED", \
    "--add-exports", "jdk.unsupported/sun.misc=ALL-UNNAMED", \
    "--add-opens", "java.base/java.lang=ALL-UNNAMED", \
    "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED", \
    "--add-opens", "java.base/java.io=ALL-UNNAMED", \
    "--add-opens", "java.base/java.util=ALL-UNNAMED", \
    "--add-opens", "java.base/java.nio=ALL-UNNAMED", \
    "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED", \
    "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED", \
    "--add-opens", "java.base/java.nio.channels.spi=ALL-UNNAMED", \
    "-jar", "/app/app.jar", "start"]
