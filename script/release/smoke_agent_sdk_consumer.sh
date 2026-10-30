#!/usr/bin/env bash
set -euo pipefail

stage=$(realpath "$1")
version=$2
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
project=$(mktemp -d)
trap 'rm -rf "$project"' EXIT
mkdir -p "$project/src/main/java"

cat > "$project/settings.gradle.kts" <<'EOF'
rootProject.name = "ifed-agent-sdk-smoke"
EOF
cat > "$project/build.gradle.kts" <<'EOF'
plugins { application }
repositories {
  maven { url = uri(System.getenv("IFED_MAVEN_STAGE")) }
  mavenCentral()
}
dependencies { implementation("org.jetbrains.ifed:agent-sdk:${System.getenv("IFED_SDK_VERSION")}") }
application { mainClass.set("SdkConsumer") }
EOF
cat > "$project/src/main/java/SdkConsumer.java" <<'EOF'
import org.jetbrains.ifed.agent.factory.AgentConfig;
import org.jetbrains.ifed.agent.factory.AgentFactory;

public class SdkConsumer {
  Object compileApi(AgentConfig config) {
    return AgentFactory.INSTANCE.create(config, null);
  }

  public static void main(String[] args) throws Exception {
    for (String name : new String[] {
      "org.jetbrains.ifed.agent.factory.AgentFactory",
      "org.jetbrains.ifed.agent.factory.AgentConfig",
      "org.jetbrains.ifed.agent.api.AgentApi"
    }) {
      Class.forName(name);
    }
  }
}
EOF

IFED_MAVEN_STAGE="$stage" IFED_SDK_VERSION="$version" \
  "$root/gradlew" -p "$project" run --no-configuration-cache --quiet
