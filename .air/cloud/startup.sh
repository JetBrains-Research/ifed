#!/bin/sh
# JetBrains Air cloud startup script for the IFED repo.
# Runs after the repo is cloned, before the agent starts, on every create AND resume.
# Prepares the four-language toolchain: Java/Kotlin, C++, Rust, Python.
# MUST be idempotent — every step is guarded so a resume does no heavy or duplicate work.
# Env exported here does NOT reach the agent; append to ~/.bashrc (once) for that.
# Docs: https://www.jetbrains.com/help/air/execution-environments.html
set -e

# Use sudo only when not already root (the env user has sudo rights).
SUDO=""
if [ "$(id -u)" -ne 0 ]; then
  SUDO="sudo"
fi

# --- System packages: JDK 17 (JVM services), C++ toolchain (libtorch bridge), python3 ---
# Install only if a representative binary is missing, so resume is a no-op.
if ! command -v javac >/dev/null 2>&1 || ! command -v cmake >/dev/null 2>&1 || ! command -v g++ >/dev/null 2>&1; then
  echo '--- installing system packages (JDK 17, cmake, g++, python3, git) ---'
  $SUDO apt-get update
  $SUDO DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    openjdk-17-jdk-headless cmake g++ make pkg-config curl ca-certificates git unzip \
    python3 python3-venv python3-pip
else
  echo '--- system packages already present; skipping ---'
fi

# --- Rust toolchain 1.91.1 (tokenizers FFI staticlib; matches the bridge Dockerfiles) ---
if ! command -v cargo >/dev/null 2>&1 && [ ! -x "$HOME/.cargo/bin/cargo" ]; then
  echo '--- installing Rust 1.91.1 ---'
  curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | \
    sh -s -- -y --profile minimal --default-toolchain 1.91.1
else
  echo '--- Rust already present; skipping ---'
fi
# Make cargo available to the agent shell (only add the line once).
grep -q '.cargo/bin' "$HOME/.bashrc" 2>/dev/null || \
  echo 'export PATH="$HOME/.cargo/bin:$PATH"' >> "$HOME/.bashrc"

# --- uv (PyTorch task venvs: uv sync / uv build) ---
if ! command -v uv >/dev/null 2>&1 && [ ! -x "$HOME/.local/bin/uv" ]; then
  echo '--- installing uv ---'
  curl -LsSf https://astral.sh/uv/install.sh | sh
else
  echo '--- uv already present; skipping ---'
fi
grep -q '.local/bin' "$HOME/.bashrc" 2>/dev/null || \
  echo 'export PATH="$HOME/.local/bin:$PATH"' >> "$HOME/.bashrc"

# --- Build-time env vars for the agent (added once each) ---
# Bounds CMake parallelism when building the native bridge (mirrors Dockerfile.linux-build).
grep -q 'IFED_CMAKE_JOBS' "$HOME/.bashrc" 2>/dev/null || \
  echo 'export IFED_CMAKE_JOBS=4' >> "$HOME/.bashrc"
# Keep Gradle heap in line with gradle.properties for shadowJar tasks.
grep -q 'GRADLE_OPTS' "$HOME/.bashrc" 2>/dev/null || \
  echo 'export GRADLE_OPTS="-Dorg.gradle.jvmargs=-Xmx4g"' >> "$HOME/.bashrc"

# --- Docker: native builds run in containers, so the daemon needs two things ---
# On macOS/Docker Desktop both are provided out of the box; a bare Linux daemon is not.
if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  # (1) Cross-arch emulation: the seccomp module builds BOTH x86_64 and aarch64
  #     binaries via `docker run --platform linux/{amd64,arm64}`. Without qemu/binfmt
  #     the non-host arch dies with "exec /bin/sh: exec format error". Register once.
  if ! docker run --rm --platform linux/arm64 alpine:3 true >/dev/null 2>&1; then
    echo '--- registering qemu/binfmt for cross-arch Docker builds ---'
    docker run --privileged --rm tonistiigi/binfmt --install all >/dev/null 2>&1 || \
      echo 'binfmt registration failed (non-fatal; only cross-arch native builds affected)'
  else
    echo '--- cross-arch Docker emulation already available; skipping ---'
  fi
  # (2) Pin python:3.11-slim to a bookworm base. The bare tag now resolves to Debian
  #     trixie, which dropped openjdk-17-jdk-headless (the server bridge build needs it).
  #     Tag a bookworm image locally so `docker run python:3.11-slim` uses it.
  if ! docker image inspect python:3.11-slim >/dev/null 2>&1; then
    echo '--- pinning python:3.11-slim -> bookworm (has openjdk-17) ---'
    docker pull --platform linux/amd64 python:3.11-slim-bookworm >/dev/null 2>&1 && \
      docker tag python:3.11-slim-bookworm python:3.11-slim || \
      echo 'bookworm pin failed (non-fatal; server bridge build may fail on trixie)'
  else
    echo '--- python:3.11-slim image already present; skipping ---'
  fi
else
  echo '--- Docker not available; skipping native cross-build setup ---'
fi

# --- Temporal TLS certs (only if a generator exists and certs are missing) ---
if [ ! -e temporal/certs/ca.cert ] && [ -x temporal/generate_certs.sh ]; then
  echo '--- generating Temporal TLS certs ---'
  ( cd temporal && ./generate_certs.sh )
else
  echo '--- Temporal certs present or no generator script; skipping ---'
fi

# --- Warm the Gradle wrapper / validate the JDK toolchain (guarded by a marker) ---
if [ ! -f "$HOME/.ifed-startup-gradle-warmed" ]; then
  echo '--- validating Gradle wrapper + JDK ---'
  ./gradlew --version && touch "$HOME/.ifed-startup-gradle-warmed" || \
    echo 'gradle wrapper validation failed (non-fatal; agent still starts)'
else
  echo '--- Gradle wrapper already warmed; skipping ---'
fi

echo '=== IFED cloud startup complete ==='
