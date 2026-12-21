#!/usr/bin/env bash
# Builds flairquery/demo-app:fixed: the demo app as committed (HEAD) plus the code fixes selected by `mr`, so that
# the infrastructure is sized on the application with its proven fixes (phase 6: never size for waste).
#
#   scripts/image-fixed.sh [MR_DIR]   (default target/mr) -> target/docker/fixed/fixes.txt: the fixes it contains
#
# Each run builds in a new directory under target/docker/fixed (nothing is deleted; `mvnw clean` empties target/).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MR="$(cd "${1:-$ROOT/target/mr}" && pwd)"
OUT="$ROOT/target/docker/fixed"

mkdir -p "$OUT"
WORK="$(mktemp -d "$OUT/build.XXXXXX")"
mkdir "$WORK/src" "$WORK/image"
git -C "$ROOT" archive HEAD | tar -xf - -C "$WORK/src"
python3 -I - "$MR/index.json" > "$WORK/fixes.txt" <<'PY'
import json, sys
for e in json.load(open(sys.argv[1])):
    if e["decision"] == "SELECTED":
        print(e["fix"])
PY
[ -s "$WORK/fixes.txt" ] || { echo "no selected fix in $MR/index.json" >&2; exit 1; }
while read -r fix; do
  # the copy lives inside this repository: git must not resolve the paths against it
  (cd "$WORK/src" && GIT_CEILING_DIRECTORIES="$WORK" git apply --whitespace=nowarn "$MR/$fix/$fix.patch")
  echo "applied $fix"
done < "$WORK/fixes.txt"
(cd "$WORK/src" && ./mvnw -B -q -pl demo-app -am package -DskipTests)
cp "$WORK/src/demo-app/target/flairquery-demo-app.jar" "$WORK/image/"
docker build -q -t flairquery/demo-app:fixed -f "$ROOT/deploy/images/demo-app/Dockerfile" "$WORK/image"
# last: the list says what the image just built contains
cp "$WORK/fixes.txt" "$OUT/fixes.txt"
