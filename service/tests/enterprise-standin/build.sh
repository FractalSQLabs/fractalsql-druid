#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Builds the stand-in enterprise library. usage: build.sh OUT.jar [full|nopf|noreq]
#   nopf   without the multimodal portfolio
#   noreq  without the ledger, which the daemon requires
set -euo pipefail
out="$1"; variant="${2:-full}"
here="$(cd "$(dirname "$0")" && pwd)"
core="$here/../../../include/common/libfractalsql-community-sovereign-java.jar"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
sources=()
while IFS= read -r f; do
    case "$variant:$f" in
        nopf:*/MultimodalPortfolio.java) continue;;
        noreq:*/EnterpriseLedger.java) continue;;
    esac
    sources+=("$f")
done < <(find "$here/com" -name '*.java' | sort)
javac --release 17 -cp "$core" -d "$work" "${sources[@]}"
jar --create --file "$out" -C "$work" com
