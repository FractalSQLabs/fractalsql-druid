#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
#
# Builds the FractalSQL for Apache Druid release bundle from what is already built:
#
#   druid-extension/target/fractalsql-druid-<version>.jar    (mvn package)
#   service/build/jvm/fractalsqld.jar                        (make -C service jvm)
#   mcp/fractalsql-druid-mcp                                 (make -C mcp: one file, Java)
#   include/common/*.jar                                     the engine and the reasoning provider in Java (vendored)
#
# Everything in a bundle is Java and scripts, so one package serves every CPU: there is no per-architecture build.
#
# Output (dist/packages/). The file names carry no version, so that
# .../releases/latest/download/<name> always points at the newest release; the version is inside.
#   fractalsql-druid-linux.tar.gz             (Linux)
#   fractalsql-druid.deb                      (Linux, with dpkg-deb or ar; Architecture: all)
#   fractalsql-druid.rpm                      (Linux, when rpmbuild is available; noarch)
#   fractalsql-druid-macos.zip                (macOS)
# Every package puts the MCP server's two lock files beside its executable, which is where the server looks.
#
# usage: scripts/package.sh [--version X]
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT="$PWD"

VERSION="$(sed -n 's#.*<version>\(.*\)</version>.*#\1#p' druid-extension/pom.xml | head -1)"
case "$(uname -s)" in Linux) OSNAME=linux;; Darwin) OSNAME=darwin;; *) echo "unsupported system $(uname -s)" >&2; exit 2;; esac
while [ $# -gt 0 ]; do
  case "$1" in --version) VERSION="$2"; shift;; *) echo "unknown option $1" >&2; exit 2;; esac
  shift
done

JAR="druid-extension/target/fractalsql-druid-$VERSION.jar"
for f in "$JAR" service/build/jvm/fractalsqld.jar mcp/fractalsql-druid-mcp; do
  [ -f "$f" ] || { echo "missing $f: build it first (make -C service, make -C mcp, mvn -f druid-extension/pom.xml package)" >&2; exit 1; }
done

# The jars are the same bytes on every platform. They are checked against the checksums vendored with them. The daemon will not
# load a reasoning provider without its signature.
JARS="libfractalsql-community-sovereign-java.jar fractalsql-reasoning-http.jar fractalsql-reasoning-http.jar.sig"
for j in $JARS; do
  [ -f "include/common/$j" ] || { echo "missing include/common/$j" >&2; exit 1; }
  want="$(awk -v n="$j" '$2 == n { print $1 }' include/common/.artifacts.sha256)"
  if command -v sha256sum >/dev/null 2>&1; then got="$(sha256sum "include/common/$j" | cut -d' ' -f1)"
  else got="$(shasum -a 256 "include/common/$j" | cut -d' ' -f1)"; fi
  [ -n "$want" ] && [ "$want" = "$got" ] || { echo "include/common/$j does not match include/common/.artifacts.sha256" >&2; exit 1; }
done

OUT="$ROOT/dist/packages"; STAGE="$(mktemp -d)"; NAME="fractalsql-druid-$VERSION"
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$OUT" "$STAGE/$NAME"/{extensions/fractalsql-druid,fractalsqld,bin,mcp,docs,conf}

install -m 0644 "$JAR" "$STAGE/$NAME/extensions/fractalsql-druid/fractalsql-druid.jar"
install -m 0644 service/build/jvm/fractalsqld.jar "$STAGE/$NAME/fractalsqld/"
for j in $JARS; do
  install -m 0644 "include/common/$j" "$STAGE/$NAME/fractalsqld/"
done
# The enterprise library is licensed and never vendored here. It goes into a bundle only when it was dropped beside the community
# engine, and only with its signature: the daemon will not load an unsigned library.
ENTJAR="include/common/libfractalsql-enterprise-sovereign-java.jar"
if [ -f "$ENTJAR" ]; then
  [ -f "$ENTJAR.sig" ] || { echo "$ENTJAR has no .sig beside it" >&2; exit 1; }
  mkdir -p "$STAGE/$NAME/fractalsqld/enterprise"
  install -m 0644 "$ENTJAR" "$ENTJAR.sig" "$STAGE/$NAME/fractalsqld/enterprise/"
fi
install -m 0755 packaging/common/fractalsqld.sh "$STAGE/$NAME/bin/fractalsqld"
install -m 0755 scripts/install.sh "$STAGE/$NAME/install.sh"
install -m 0755 packaging/common/fsqlctl.sh "$STAGE/$NAME/bin/fsqlctl"
install -m 0755 mcp/fractalsql-druid-mcp "$STAGE/$NAME/bin/fractalsql-druid-mcp"
install -m 0755 scripts/ledger-collect.sh "$STAGE/$NAME/bin/fractalsql-ledger-collect"
install -m 0755 scripts/ledger-check.py "$STAGE/$NAME/bin/fractalsql-ledger-check"
install -m 0644 mcp/.mcp-schema-lock mcp/.mcp-safety-annotations-lock "$STAGE/$NAME/bin/"
install -m 0644 mcp/manifest.json mcp/README.md mcp/RUN.txt "$STAGE/$NAME/mcp/"
install -m 0640 packaging/common/fractalsqld.conf.example "$STAGE/$NAME/conf/"
install -m 0644 packaging/common/fractalsqld.env.example "$STAGE/$NAME/conf/"
install -m 0644 packaging/common/fractalsqld.service "$STAGE/$NAME/conf/"
install -m 0644 docs/*.md "$STAGE/$NAME/docs/"
install -m 0644 LICENSE README.md THIRD-PARTY-NOTICES.md "$STAGE/$NAME/"

if [ "$OSNAME" = darwin ]; then
  command -v zip >/dev/null 2>&1 || { echo "zip is required to build the macOS archive" >&2; exit 1; }
  rm -f "$OUT/fractalsql-druid-macos.zip"
  ( cd "$STAGE" && zip -qr "$OUT/fractalsql-druid-macos.zip" "$NAME" )
  echo "wrote $OUT/fractalsql-druid-macos.zip"
else
  tar -C "$STAGE" -czf "$OUT/fractalsql-druid-linux.tar.gz" "$NAME"
  echo "wrote $OUT/fractalsql-druid-linux.tar.gz"
fi

# A .deb is an ar archive of debian-binary, control.tar.gz and data.tar.gz. dpkg-deb is used when it is there; the release builds
# on a Red Hat style image (an old glibc, so the binaries run on older distributions), which has no dpkg, so ar and tar do the same.
build_deb() {   # build_deb <staged-root> <output.deb>
  if command -v dpkg-deb >/dev/null 2>&1; then
    dpkg-deb --root-owner-group -b "$1" "$2" >/dev/null
    return
  fi
  command -v ar >/dev/null 2>&1 || { echo "neither dpkg-deb nor ar is available: cannot build the .deb" >&2; return 1; }
  local w; w="$(mktemp -d)"
  printf '2.0\n' > "$w/debian-binary"
  tar --owner=0 --group=0 --numeric-owner -C "$1/DEBIAN" -czf "$w/control.tar.gz" .
  tar --owner=0 --group=0 --numeric-owner --exclude=./DEBIAN -C "$1" -czf "$w/data.tar.gz" .
  rm -f "$2"
  ( cd "$w" && ar rc "$2" debian-binary control.tar.gz data.tar.gz )
  rm -rf "$w"
}

if [ "$OSNAME" = linux ] && { command -v dpkg-deb >/dev/null 2>&1 || command -v ar >/dev/null 2>&1; }; then
  D="$STAGE/deb"; L="$D/usr/lib/fractalsql-druid"
  mkdir -p "$D/DEBIAN" "$L" "$D/usr/bin" "$D/etc/fractalsql" "$D/lib/systemd/system" "$D/usr/share/doc/fractalsql-druid"
  cp -r "$STAGE/$NAME/extensions" "$STAGE/$NAME/fractalsqld" "$STAGE/$NAME/mcp" "$L/"
  install -m 0755 "$STAGE/$NAME/bin/fractalsqld" "$STAGE/$NAME/bin/fsqlctl" "$STAGE/$NAME/bin/fractalsql-druid-mcp" "$D/usr/bin/"
  install -m 0755 "$STAGE/$NAME/bin/fractalsql-ledger-collect" "$STAGE/$NAME/bin/fractalsql-ledger-check" "$D/usr/bin/"
  install -m 0644 "$STAGE/$NAME/bin/.mcp-schema-lock" "$STAGE/$NAME/bin/.mcp-safety-annotations-lock" "$D/usr/bin/"
  install -m 0640 packaging/common/fractalsqld.conf.example "$D/etc/fractalsql/fractalsqld.conf"
  install -m 0644 packaging/common/fractalsqld.env.example "$D/etc/fractalsql/fractalsqld.env"
  install -m 0644 packaging/common/fractalsqld.service "$D/lib/systemd/system/"
  cp "$STAGE/$NAME/docs/"*.md "$D/usr/share/doc/fractalsql-druid/"
  install -Dm0644 mcp/RUN.txt "$D/usr/share/doc/fractalsql-druid/mcp/RUN.txt"
  install -m 0644 LICENSE "$D/usr/share/doc/fractalsql-druid/copyright"
  install -m 0644 THIRD-PARTY-NOTICES.md "$D/usr/share/doc/fractalsql-druid/"
  # md5sums and Installed-Size are what dpkg and apt tooling expect to find in a package
  ( cd "$D" && find . -type f -not -path './DEBIAN/*' -printf '%P\0' | sort -z | xargs -0 md5sum > DEBIAN/md5sums )
  ISIZE="$(du -sk --exclude=DEBIAN "$D" | cut -f1)"
  sed "s/@VERSION@/$VERSION/; /^Architecture:/a Installed-Size: $ISIZE" packaging/debian/control > "$D/DEBIAN/control"
  install -m 0755 packaging/debian/postinst "$D/DEBIAN/postinst"
  install -m 0755 packaging/debian/prerm "$D/DEBIAN/prerm"
  printf "%s\n" "/etc/fractalsql/fractalsqld.conf" "/etc/fractalsql/fractalsqld.env" > "$D/DEBIAN/conffiles"
  build_deb "$D" "$OUT/fractalsql-druid.deb"
  echo "wrote $OUT/fractalsql-druid.deb"
fi

# The RPM is built from the same staged bundle: packaging/rpm/fractalsql-druid.spec unpacks it from SOURCES/stage.
if [ "$OSNAME" = linux ] && command -v rpmbuild >/dev/null 2>&1; then
  R="$(mktemp -d)"
  mkdir -p "$R"/SOURCES "$R"/SPECS "$R"/BUILD "$R"/RPMS "$R"/SRPMS "$R"/BUILDROOT
  cp -R "$STAGE/$NAME" "$R/SOURCES/stage"
  rpmbuild -bb --define "_topdir $R" --define "pkg_version $VERSION" packaging/rpm/fractalsql-druid.spec >/dev/null
  for f in "$R"/RPMS/*/*.rpm; do cp "$f" "$OUT/fractalsql-druid.rpm"; echo "wrote $OUT/fractalsql-druid.rpm"; done
  rm -rf "$R"
fi
