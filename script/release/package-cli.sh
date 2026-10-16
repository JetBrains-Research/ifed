#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 3 ]]; then
  echo "usage: $0 <shaded-jar> <third-party-notices> <output-dir>" >&2
  exit 2
fi

jar=$1
notices=$2
output=$3
root=$(cd "$(dirname "$0")/../.." && pwd)
[[ -f "$jar" && -s "$jar" ]] || { echo "Missing shaded JAR: $jar" >&2; exit 1; }
[[ -f "$notices" && -s "$notices" ]] || { echo "Missing reviewed third-party notices: $notices" >&2; exit 1; }

mkdir -p "$output"
output=$(cd "$output" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/ifed"
cp "$jar" "$work/ifed/ifed.jar"
cp "$root/LICENSE" "$work/ifed/LICENSE"
cp "$notices" "$work/ifed/THIRD_PARTY_NOTICES.txt"
cat > "$work/ifed/ifed" <<'LAUNCHER'
#!/usr/bin/env bash
set -euo pipefail
directory=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
exec java -Djava.awt.headless=true -jar "$directory/ifed.jar" "$@"
LAUNCHER
chmod +x "$work/ifed/ifed"

version="$(date -u +%y%m%d).$(shasum -a 256 "$jar" | cut -c1-8)"
name="ifed-$version.tar.gz"
archive="$output/$name"
[[ ! -e "$archive" && ! -e "$archive.sha256" ]] || { echo "Archive already exists: $archive" >&2; exit 1; }
candidate="$work/$name"
COPYFILE_DISABLE=1 tar -czf "$candidate" -C "$work" ifed
shasum -a 256 "$candidate" | awk -v name="$name" '{print $1 "  " name}' > "$candidate.sha256"
python3 "$root/script/release/check-cli.py" "$candidate"
mv "$candidate" "$archive"
mv "$candidate.sha256" "$archive.sha256"
printf '%s\n' "$version" > "$output/version.txt"
printf '%s\n' "$archive"
