#!/usr/bin/env bash
# FlairQuery lint of a change: the base commit checked out in a worktree, both trees linted, only the differences
# reported as GitHub annotations (+ job summary). Run from the repository root.
# Env: FQ_JAR (analyzer jar), FQ_SOURCE (app dir, default .), FQ_BASE (base commit), FQ_FAIL_ON (none|never-read),
# FQ_FORMAT (github|text, default github). Locally: make lint BASE=<git ref>.
set -uo pipefail
src="${FQ_SOURCE:-.}"
out="${RUNNER_TEMP:-/tmp}/fq-lint"
summary="${GITHUB_STEP_SUMMARY:-/dev/null}"

if [ -z "${FQ_BASE:-}" ]; then
  echo "::notice title=FlairQuery lint::no base commit (not a pull request): full report of $src"
  java -jar "$FQ_JAR" lint --source "$src" --out "$out" --fail-on "${FQ_FAIL_ON:-none}"
  exit $?
fi

wt="${RUNNER_TEMP:-/tmp}/fq-lint-base-$$"
git cat-file -e "$FQ_BASE^{commit}" 2>/dev/null || git fetch -q --no-tags --depth=1 origin "$FQ_BASE" || exit 2
git worktree add -q --detach "$wt" "$FQ_BASE" || exit 2
trap 'git worktree remove --force "$wt" >/dev/null 2>&1' EXIT
if [ ! -d "$wt/$src" ]; then
  echo "::notice title=FlairQuery lint::$src does not exist on the base: every association is new"
  mkdir -p "$wt/$src"
fi
java -jar "$FQ_JAR" lint --source "$src" --base "$wt/$src" --out "$out" --format "${FQ_FORMAT:-github}" --fail-on "${FQ_FAIL_ON:-none}"
rc=$?
[ -f "$out/lint-diff.md" ] && cat "$out/lint-diff.md" >> "$summary"
exit $rc
