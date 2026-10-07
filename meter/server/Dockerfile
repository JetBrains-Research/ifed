# check=skip=FromPlatformFlagConstDisallowed
FROM --platform=linux/amd64 ubuntu:noble AS bridge-x86-amd64
COPY script/native/compile-python-bridge.sh /build-scripts/compile-python-bridge.sh
RUN sh /build-scripts/compile-python-bridge.sh install
COPY meter/server/src/main/cpp /src
RUN sh /build-scripts/compile-python-bridge.sh compile /src meter_jni_bridge.cpp /libmeter_bridge-linux-x86_64.so

# empty placeholder; an arm64 image never loads the x86_64 lib
FROM ubuntu:noble AS bridge-x86-arm64
RUN : > /libmeter_bridge-linux-x86_64.so

FROM bridge-x86-${TARGETARCH} AS bridge-x86

FROM --platform=linux/arm64 ubuntu:noble AS bridge-arm-arm64
COPY script/native/compile-python-bridge.sh /build-scripts/compile-python-bridge.sh
RUN sh /build-scripts/compile-python-bridge.sh install
COPY meter/server/src/main/cpp /src
RUN sh /build-scripts/compile-python-bridge.sh compile /src meter_jni_bridge.cpp /libmeter_bridge-linux-aarch64.so

# empty placeholder; an amd64 image never loads the aarch64 lib
FROM ubuntu:noble AS bridge-arm-amd64
RUN : > /libmeter_bridge-linux-aarch64.so

FROM bridge-arm-${TARGETARCH} AS bridge-arm

FROM gradle:9.1.0-jdk17 AS build
WORKDIR /workspace
COPY . .
COPY --from=bridge-x86 /libmeter_bridge-linux-x86_64.so meter/server/build/generated-resources/libmeter_bridge-linux-x86_64.so
COPY --from=bridge-arm /libmeter_bridge-linux-aarch64.so meter/server/build/generated-resources/libmeter_bridge-linux-aarch64.so
RUN --mount=type=cache,id=gradle-meter,target=/root/.gradle,sharing=locked \
    gradle :meter:server:shadowJar --no-daemon -x compileMeterBridge_linux_x86_64 -x compileMeterBridge_linux_aarch64 -x compileMeterBridge_osx_aarch64

FROM eclipse-temurin:21-jre-noble AS runtime
ENV PORT=8000
EXPOSE 8000
RUN apt-get update && apt-get install -y --no-install-recommends \
    tini python3 python3-venv python3-pip libpython3.12 && \
    rm -rf /var/lib/apt/lists/*
# uv is not packaged in apt; pull the static binary from the official image.
COPY --from=ghcr.io/astral-sh/uv:0.11.31 /uv /uvx /bin/
COPY meter/python /tmp/meter-python
RUN --mount=type=cache,target=/root/.cache/uv,id=uv-cache-meter \
    UV_PROJECT_ENVIRONMENT=/opt/meter-venv uv sync --frozen --no-editable --project /tmp/meter-python && \
    chmod -R a+rX /opt/meter-venv && \
    rm -rf /tmp/meter-python
ENV IFED_METER_VENV_DIR=/opt/meter-venv
USER nobody
WORKDIR /app
COPY --from=build /workspace/meter/server/build/libs/*-all.jar /app/app.jar
ENTRYPOINT [ "/usr/bin/tini", "--" ]
CMD ["java", "-jar", "/app/app.jar"]
