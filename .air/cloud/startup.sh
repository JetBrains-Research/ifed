#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

if ! docker info >/dev/null 2>&1; then
  sudo -n sh -c 'nohup dockerd >/tmp/ifed-docker.log 2>&1 </dev/null &'
fi

prepare_docker() {
  until docker info >/dev/null 2>&1; do sleep 3; done
  mountpoint -q /proc/sys/fs/binfmt_misc || sudo mount -t binfmt_misc binfmt_misc /proc/sys/fs/binfmt_misc
  docker run --privileged --rm tonistiigi/binfmt@sha256:400a4873b838d1b89194d982c45e5fb3cda4593fbfd7e08a02e76b03b21166f0 --install arm64
}

if [[ ${AIR_STARTUP_MODE:-task} != warmup ]]; then
  prepare_docker > /tmp/ifed-docker-prepare.log 2>&1 &
fi

healthcheck() {
  until docker info >/dev/null 2>&1; do
    echo "Waiting for Docker (see /tmp/ifed-docker.log)"
    sleep 3
  done
  prepare_docker
  echo 'Running IFED tiny-tier unit smoke tests'
  bash ./test.sh --tiny
}

# Warmup populates Gradle dependencies and compiled outputs in the snapshot.
# Task launches reuse those files and do not wait for a build.
if [[ ${AIR_STARTUP_MODE:-task} == warmup ]]; then
  echo 'Installing Java 17 and native development tools'
  sudo apt-get update
  sudo apt-get install -y openjdk-17-jdk build-essential cmake ninja-build pkg-config python3-dev python3-venv unzip curl
  if [[ ! -x $HOME/.cargo/bin/cargo ]]; then
    curl -fsSL https://sh.rustup.rs -o /tmp/ifed-rustup.sh
    sh /tmp/ifed-rustup.sh -y --profile minimal
  fi
  export PATH="$HOME/.cargo/bin:$PATH"
  java_home="/usr/lib/jvm/java-17-openjdk-$(dpkg --print-architecture)"
  mkdir -p "$HOME/.config/ifed"
  printf 'export JAVA_HOME=%q\nexport PATH="$HOME/.cargo/bin:$JAVA_HOME/bin:$PATH"\n' "$java_home" > "$HOME/.config/ifed/environment.sh"
  profile="$HOME/.profile"
  for candidate in "$HOME/.bash_profile" "$HOME/.bash_login" "$HOME/.profile"; do
    if [[ -f $candidate ]]; then profile=$candidate; break; fi
  done
  for target in "$profile" "$HOME/.bashrc"; do
    touch "$target"
    grep -qF '# IFED development environment' "$target" || printf '\n# IFED development environment\n. "$HOME/.config/ifed/environment.sh"\n' >> "$target"
  done
  source "$HOME/.config/ifed/environment.sh"
  mkdir -p "$HOME/.gradle"
  touch "$HOME/.gradle/gradle.properties"
  if ! grep -q '^org.gradle.workers.max=' "$HOME/.gradle/gradle.properties"; then
    printf '\norg.gradle.workers.max=2\norg.gradle.parallel=false\n' >> "$HOME/.gradle/gradle.properties"
  fi
  export CMAKE_BUILD_PARALLEL_LEVEL=2
  export CARGO_BUILD_JOBS=2
  echo 'Priming Gradle and checking the development environment'
  healthcheck
fi
