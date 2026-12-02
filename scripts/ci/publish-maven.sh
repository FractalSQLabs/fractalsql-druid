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
first="$(mktemp)"
merged=""
trap 'rm -f "$out" "$first" ${merged:+"$merged"}' EXIT

upload() {
  local with="${1:-$settings}"
  mvn -B -s "$with" deploy:deploy-file \
    -Dfile="$jar" -DpomFile="$pom" \
    -DrepositoryId=github -Durl="$url" >"$out" 2>&1
}

# The first failure is kept: a later attempt says why it failed, but the first
# says why the upload did not go through at all.
keep_first() {
  [ -s "$first" ] || cp "$out" "$first"
}

# Maven reads one settings file, and the mirror file carries the mirror but no
# credentials: used on its own it uploads with none, and GitHub Packages answers
# 401. The mirror is therefore merged into the settings that carry the
# credentials, so the fallback asks the mirror for the plugins and still
# authenticates the upload.
mirror_settings() {
  local merged="$1"
  python3 - "$settings" "$mirror" "$merged" <<'PY'
import re, sys

credentials, mirror, out = sys.argv[1:4]


def block(text, tag):
    m = re.search(r"<%s\b.*?</%s>" % (tag, tag), text, re.S)
    return m.group(0) if m else ""


creds = open(credentials, encoding="utf-8").read()
mirr = open(mirror, encoding="utf-8").read()
servers = block(creds, "servers")
mirrors = block(mirr, "mirrors")
if not servers:
    sys.exit("the settings file carries no <servers> to authenticate the upload with")
if not mirrors:
    sys.exit("the mirror file carries no <mirrors>")
doc = ('<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0" '
       'xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" '
       'xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.0.0 '
       'https://maven.apache.org/xsd/settings-1.0.0.xsd">'
       + servers + mirrors + "</settings>")
open(out, "w", encoding="utf-8").write(doc)
PY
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
  keep_first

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
    echo "the first attempt said:"
    tail -20 "$first" >&2
    exit 1
  fi
  attempt=$((attempt + 1))
  if [ "$attempt" = 3 ] && [ -n "$mirror" ]; then
    # Central refuses a runner that asks for a lot at once, and that refusal can outlast a wait.
    echo "Central is refusing this runner; asking the mirror instead"
    # The mirror carries the credentials with it: a mirror file alone would upload
    # without them, and GitHub Packages would answer 401.
    merged="$(mktemp)"
    if mirror_settings "$merged"; then
      upload "$merged" && { echo "the extension jar $version is published to GitHub Packages"; exit 0; }
    else
      echo "the mirror settings could not be combined with the upload credentials"
    fi
    rm -f "$merged"
    merged=""
    echo "the upload did not go through:"
    tail -20 "$out" >&2
    echo "the first attempt said:"
    tail -20 "$first" >&2
    exit 1
  fi
  echo "the upload did not go through; trying again in 20s"
  sleep 20
done
