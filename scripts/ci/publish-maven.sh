#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
#
# Publish the extension jar to GitHub Packages.
#
#   publish-maven.sh SETTINGS_XML JAR POM REPOSITORY PACKAGE VERSION
#
# REPOSITORY is the GitHub repository as owner/name (for example FractalSQLabs/fractalsql-druid):
# GitHub Packages serves it at /owner/name, and the owner is where its API keeps the versions.
#
# A version in GitHub Packages is immutable: publishing the same version again is refused with
# 409. A release cut again for the same version -- the tag moved to a new commit -- finds the
# earlier one there. What happens then is a decision, not a mechanic:
#
#   FSQL_PUBLISH_REPLACE unset   the publish stops and says the version is already there. Nothing
#                                that was published is touched, and the release says what it left
#                                in place.
#   FSQL_PUBLISH_REPLACE=1       the published version is removed and the jar this release built
#                                takes its place, so what Maven resolves and what the release ships
#                                are the same bytes. This deletes a published version, so it is
#                                asked for rather than done by default.
#
# A repository that rate-limits the upload is worth another try; anything else is reported.
set -uo pipefail

settings="$1"; jar="$2"; pom="$3"; repository="$4"; package="$5"; version="$6"; mirror="$7"
if [ -z "$settings" ] || [ -z "$jar" ] || [ -z "$pom" ] || [ -z "$repository" ] || [ -z "$package" ] || [ -z "$version" ]; then
  echo "usage: publish-maven.sh SETTINGS_XML JAR POM REPOSITORY PACKAGE VERSION [MIRROR_SETTINGS_XML]" >&2
  exit 2
fi

api="https://api.github.com"
owner="${repository%%/*}"
url="https://maven.pkg.github.com/$(echo "$repository" | tr 'A-Z' 'a-z')"
out="$(mktemp)"
trap 'rm -f "$out"' EXIT

upload() {
  local with="${1:-$settings}"
  mvn -B -s "$with" deploy:deploy-file \
    -Dfile="$jar" -DpomFile="$pom" \
    -DrepositoryId=github -Durl="$url" >"$out" 2>&1
}

# The id the packages API knows this version by. A Maven package is listed under its artifact id,
# and under the group and artifact together; both are tried, because the API accepts either.
version_id() {
  local name id group
  group="$(sed -n 's#.*<groupId>\(.*\)</groupId>.*#\1#p' "$pom" | head -1)"
  for name in "$package" "${group:+$group%3A}$package"; do
    id="$(curl -fsS -H "Authorization: Bearer ${GH_TOKEN:-}" -H "Accept: application/vnd.github+json" \
      "$api/orgs/$owner/packages/maven/$name/versions" 2>/dev/null \
      | python3 -c '
import json, sys
try:
    versions = json.load(sys.stdin)
except Exception:
    sys.exit(1)
want = sys.argv[1]
for v in versions if isinstance(versions, list) else []:
    if v.get("name") == want:
        print(v["id"])
        break
' "$version" 2>/dev/null)"
    if [ -n "$id" ]; then
      echo "$name $id"
      return 0
    fi
  done
  return 1
}

remove_published() {
  local found name id
  if ! found="$(version_id)"; then
    echo "could not find the published version $version to remove; it may have to be removed by hand"
    return 1
  fi
  name="${found%% *}"; id="${found##* }"
  echo "removing the published version $id of $name"
  if curl -fsS -X DELETE -H "Authorization: Bearer ${GH_TOKEN:-}" -H "Accept: application/vnd.github+json" \
      "$api/orgs/$owner/packages/maven/$name/versions/$id" >/dev/null 2>&1; then
    return 0
  fi
  echo "could not remove the published version; it may have to be removed by hand"
  return 1
}

attempt=1
while :; do
  if upload; then
    echo "the extension jar $version is published to GitHub Packages"
    exit 0
  fi

  if grep -q "HTTP Status: 409" "$out"; then
    if [ "${FSQL_PUBLISH_REPLACE:-0}" != 1 ]; then
      echo "version $version is already in GitHub Packages; the jar there was published earlier and is left in place."
      echo "Set FSQL_PUBLISH_REPLACE=1 to publish this release's jar over it."
      exit 0
    fi
    echo "version $version is already in GitHub Packages; replacing it with the jar this release built"
    remove_published || true
    # The removal takes a moment to take effect: keep trying the upload for a while.
    for _ in $(seq 1 20); do
      sleep 15
      if upload; then
        echo "the extension jar $version is published to GitHub Packages"
        exit 0
      fi
      grep -q "HTTP Status: 409" "$out" || break
    done
  fi

  if [ "$attempt" -ge 3 ]; then
    echo "the upload did not go through:"
    tail -20 "$out" >&2
    exit 1
  fi
  attempt=$((attempt + 1))
  if [ "$attempt" = 3 ] && [ -n "$mirror" ]; then
    # Central refuses a runner that asks for a lot at once, and that refusal can outlast a wait.
    echo "Central is refusing this runner; asking the mirror instead"
    upload "$mirror" && { echo "the extension jar $version is published to GitHub Packages"; exit 0; }
    echo "the upload did not go through:"
    tail -20 "$out" >&2
    exit 1
  fi
  echo "the upload did not go through; trying again in 20s"
  sleep 20
done
