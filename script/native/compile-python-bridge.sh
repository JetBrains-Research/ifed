#!/bin/sh
set -eu

case "${1:-}" in
  install)
    apt-get update -qq -o Acquire::Retries=3
    apt-get install -y -qq -o Acquire::Retries=3 g++ python3-dev openjdk-17-jdk-headless
    ;;
  compile)
    source_dir=$2
    entry=$3
    output=$4
    deb_arch=$(dpkg --print-architecture)
    mkdir -p "$(dirname "$output")"
    g++ -O2 -shared -fPIC -std=c++17 \
      -I"/usr/lib/jvm/java-17-openjdk-$deb_arch/include" \
      -I"/usr/lib/jvm/java-17-openjdk-$deb_arch/include/linux" \
      $(python3-config --includes) \
      -o "$output" "$source_dir/$entry" "$source_dir/python_embed.cpp" \
      -Wl,--unresolved-symbols=ignore-all
    dynamic_entries=$(readelf -d "$output")
    if printf '%s\n' "$dynamic_entries" | grep -q 'NEEDED.*libpython'; then
      echo "Error: Python bridge must resolve libpython at runtime" >&2
      exit 1
    fi
    ;;
  *) echo "Usage: $0 install | compile <source-dir> <entry.cpp> <output>" >&2; exit 1 ;;
esac
