# check=skip=FromPlatformFlagConstDisallowed
FROM --platform=linux/amd64 alpine:3 AS seccomp-x86
RUN apk add --no-cache gcc musl-dev linux-headers
COPY engine/sandbox/isolation/linux/src/main/c/seccomp-exec.c /src/seccomp-exec.c
RUN cc -O2 -static -o /seccomp-exec-x86_64 /src/seccomp-exec.c

FROM --platform=linux/arm64 alpine:3 AS seccomp-arm
RUN apk add --no-cache gcc musl-dev linux-headers
COPY engine/sandbox/isolation/linux/src/main/c/seccomp-exec.c /src/seccomp-exec.c
RUN cc -O2 -static -o /seccomp-exec-aarch64 /src/seccomp-exec.c

FROM --platform=linux/amd64 alpine:3 AS seccomp-lock-x86
RUN apk add --no-cache gcc musl-dev linux-headers openjdk17-jdk
COPY engine/sandbox/isolation/linux/src/main/c/seccomp-lock.c /src/seccomp-lock.c
RUN cc -O2 -shared -fPIC -nostdlib \
    -I/usr/lib/jvm/java-17-openjdk/include \
    -I/usr/lib/jvm/java-17-openjdk/include/linux \
    -o /libseccomp_lock-x86_64.so /src/seccomp-lock.c

FROM --platform=linux/arm64 alpine:3 AS seccomp-lock-arm
RUN apk add --no-cache gcc musl-dev linux-headers openjdk17-jdk
COPY engine/sandbox/isolation/linux/src/main/c/seccomp-lock.c /src/seccomp-lock.c
RUN cc -O2 -shared -fPIC -nostdlib \
    -I/usr/lib/jvm/java-17-openjdk/include \
    -I/usr/lib/jvm/java-17-openjdk/include/linux \
    -o /libseccomp_lock-aarch64.so /src/seccomp-lock.c

FROM --platform=linux/amd64 ubuntu:noble AS bridge-x86
RUN apt-get update -qq && apt-get install -y -qq g++ python3-dev openjdk-17-jdk-headless > /dev/null 2>&1
COPY engine/pytorch/server/src/main/cpp /src
RUN g++ -O2 -shared -fPIC -std=c++17 \
    -I/usr/lib/jvm/java-17-openjdk-amd64/include \
    -I/usr/lib/jvm/java-17-openjdk-amd64/include/linux \
    $(python3-config --includes) \
    -o /libpytorch_bridge-linux-x86_64.so \
    /src/jni_bridge.cpp /src/python_embed.cpp \
    $(python3-config --ldflags --embed)

FROM --platform=linux/arm64 ubuntu:noble AS bridge-arm
RUN apt-get update -qq && apt-get install -y -qq g++ python3-dev openjdk-17-jdk-headless > /dev/null 2>&1
COPY engine/pytorch/server/src/main/cpp /src
RUN g++ -O2 -shared -fPIC -std=c++17 \
    -I/usr/lib/jvm/java-17-openjdk-arm64/include \
    -I/usr/lib/jvm/java-17-openjdk-arm64/include/linux \
    $(python3-config --includes) \
    -o /libpytorch_bridge-linux-aarch64.so \
    /src/jni_bridge.cpp /src/python_embed.cpp \
    $(python3-config --ldflags --embed)

FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
COPY --from=seccomp-x86 /seccomp-exec-x86_64 engine/sandbox/isolation/linux/build/generated-resources/seccomp-exec-x86_64
COPY --from=seccomp-arm /seccomp-exec-aarch64 engine/sandbox/isolation/linux/build/generated-resources/seccomp-exec-aarch64
COPY --from=seccomp-lock-x86 /libseccomp_lock-x86_64.so engine/sandbox/isolation/linux/build/generated-resources/libseccomp_lock-x86_64.so
COPY --from=seccomp-lock-arm /libseccomp_lock-aarch64.so engine/sandbox/isolation/linux/build/generated-resources/libseccomp_lock-aarch64.so
COPY --from=bridge-x86 /libpytorch_bridge-linux-x86_64.so engine/pytorch/server/build/generated-resources/libpytorch_bridge-linux-x86_64.so
COPY --from=bridge-arm /libpytorch_bridge-linux-aarch64.so engine/pytorch/server/build/generated-resources/libpytorch_bridge-linux-aarch64.so
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-executor \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-executor \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-executor \
    gradle :executor:server:shadowJar --no-daemon -x compileSeccomp_x86_64 -x compileSeccomp_aarch64 -x compileSeccompLock_x86_64 -x compileSeccompLock_aarch64 -x compileServerBridge_linux_x86_64 -x compileServerBridge_linux_aarch64 -x compileServerBridge_osx_aarch64

FROM eclipse-temurin:21-jre-noble AS runtime
ENV PORT=8000
EXPOSE 8000
RUN apt-get update && apt-get install -y --no-install-recommends \
    tini util-linux iproute2 python3 python3-venv python3-pip libpython3.12 && \
    rm -rf /var/lib/apt/lists/*
# Provision the pytorch venv from the engine's pyproject.toml dependencies.
# The single source of truth is engine/pytorch/server/src/main/resources/pyproject.toml.
# Adding/upgrading a package = edit that pyproject.toml only.
COPY engine/pytorch/server/src/main/resources/pyproject.toml /tmp/pyproject.toml
COPY executor/server/build-requirements.py /tmp/build-requirements.py
RUN python3 /tmp/build-requirements.py && \
    python3 -m venv /opt/pytorch-venv && \
    /opt/pytorch-venv/bin/pip install --no-cache-dir \
      --extra-index-url https://download.pytorch.org/whl/cpu \
      --extra-index-url https://packages.jetbrains.team/pypi/p/fed/python/simple/ \
      -r /tmp/requirements.txt && \
    chmod -R a+rX /opt/pytorch-venv && \
    rm /tmp/pyproject.toml /tmp/requirements.txt /tmp/build-requirements.py
ENV PYTORCH_VENV_DIR=/opt/pytorch-venv
WORKDIR /app
COPY --from=build /workspace/executor/server/build/libs/*-all.jar /app/app.jar
COPY executor/server/entrypoint.sh /app/entrypoint.sh
RUN chmod +x /app/entrypoint.sh
ENTRYPOINT [ "/usr/bin/tini", "--", "/app/entrypoint.sh" ]
CMD ["java", "-jar", "/app/app.jar"]
