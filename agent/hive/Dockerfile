FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-testenv \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-testenv \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-testenv \
    gradle :agent:hive:shadowJar --no-daemon

FROM alpine:latest AS agent-downloader
WORKDIR /tmp
RUN apk add --no-cache curl
ARG AGENT_VERSION=0.0.17
ARG AGENT_ARCH=darwin-arm64
ARG AGENT_URL=https://packages.jetbrains.team/files/p/fed/fedor/agent/${AGENT_VERSION}/agent-${AGENT_ARCH}
RUN curl -fSL "${AGENT_URL}.tar.gz" -o agent.tar.gz && \
    curl -fSL "${AGENT_URL}.sha512" -o agent.sha512 && \
    mkdir -p /agent && \
    tar -xzf agent.tar.gz -C /agent && \
    echo "$(cat agent.sha512) /agent/agent-${AGENT_ARCH}" | sha512sum -c - && \
    chmod a+x "/agent/agent-${AGENT_ARCH}"


FROM eclipse-temurin:17-jre-jammy AS runtime
ARG AGENT_ARCH=darwin-arm64
WORKDIR /app
COPY --from=build /workspace/agent/hive/build/libs/*-all.jar /app/app.jar
COPY --from=agent-downloader /agent/agent-${AGENT_ARCH} /app/agent
ENTRYPOINT ["java", "-jar", "/app/app.jar"]