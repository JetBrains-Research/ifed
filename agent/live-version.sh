#!/bin/bash
# Print the agent's deployed version for an env. A library releases straight to prod (no stgn),
# so prod = the latest release in the Maven repo. Best-effort: prints nothing (→ "—") if creds/network unavailable.
env="${1:-prod}"
[ "$env" = "prod" ] || exit 0
url="https://packages.jetbrains.team/maven/p/ij/intellij-dependencies/org/jetbrains/ifed/agent/factory/agent-factory/maven-metadata.xml"
extract='s:.*<release>\(.*\)</release>.*:\1:p'
if [ -n "${SPACE_MAVEN_USERNAME:-}" ] && [ -n "${SPACE_MAVEN_PASSWORD:-}" ]; then
  curl -fs --connect-timeout 5 --max-time 10 -u "$SPACE_MAVEN_USERNAME:$SPACE_MAVEN_PASSWORD" "$url" 2>/dev/null | sed -n "$extract" | head -1
else
  curl -fs --connect-timeout 5 --max-time 10 "$url" 2>/dev/null | sed -n "$extract" | head -1
fi
exit 0
