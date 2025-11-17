FROM gradle:jdk17 AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.gradle/caches,id=gradle-caches-testenv \
    --mount=type=cache,target=/root/.gradle/wrapper,id=gradle-caches-testenv \
    --mount=type=cache,target=/workspace/.gradle,id=gradle-caches-testenv \
    gradle :agent:hive:shadowJar --no-daemon

FROM eclipse-temurin:17-jre-noble AS runtime
WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends \
    socat && rm -rf /var/lib/apt/lists/*

COPY --from=build /workspace/agent/hive/build/libs/*-all.jar /app/app.jar
COPY agent/hive/populations /populations
ENV AGENT_PATH="./agent"
ENV AGENT_VERSION="0.0.14"
ENV SERVER_ENDPOINT=http://localhost:9000
RUN java -jar /app/app.jar prepare ${AGENT_VERSION} ${AGENT_PATH}

# Google federated client implementation allows for http (not https) protocol using only localhost
# So, we have to redirect the port from localhost to assigner using socat
ENTRYPOINT exec sh -c \
  'socat TCP-LISTEN:9000,bind=127.0.0.1,fork TCP:${ASSIGNER_ENDPOINT} & \
  socat TCP-LISTEN:9001,bind=127.0.0.1,fork TCP:${ARTIFACT_STORAGE_ENDPOINT} & \
  java -jar /app/app.jar start ${AGENT_PATH}'
