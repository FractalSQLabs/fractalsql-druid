#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Runs the command-line client built in this tree. FSQLCTL_JAVA_OPTS adds JVM options.
# A short-lived client, also run as a health check beside the daemon: small and quick to start. The heap figure is a
# ceiling for very large results, not memory that is taken up front.
JVM="-Xms4m -Xmx${FSQLCTL_HEAP:-192m} -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 -XX:ReservedCodeCacheSize=16m -Xshare:auto"
# Paths with non-ASCII characters need a UTF-8 locale; a bare C locale would lose them.
case "${LC_ALL:-${LC_CTYPE:-${LANG:-}}}" in ""|C|POSIX) export LC_ALL=C.UTF-8 ;; esac
# shellcheck disable=SC2086
exec java $JVM ${FSQLCTL_JAVA_OPTS:-} -cp "$(dirname "$0")/jvm/fractalsqld.jar" com.fractalsqlabs.fractalsql.ctl.Fsqlctl "$@"
