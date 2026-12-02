#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# The MCP server of FractalSQL for Apache Druid: this script, followed by the server's jar. Needs Java 17 or newer. Usage: fractalsql-druid-mcp --help
# FSQL_MCP_HEAP is the heap ceiling (default 1g, which holds the largest Druid answer); FSQL_MCP_JAVA_OPTS adds JVM options.
SELF="$0"
while [ -h "$SELF" ]; do   # resolve symlinks without readlink -f, which older macOS lacks
  D="$(cd "$(dirname "$SELF")" && pwd)"; SELF="$(readlink "$SELF")"
  case "$SELF" in /*) ;; *) SELF="$D/$SELF";; esac
done
HERE="$(cd "$(dirname "$SELF")" && pwd)"
# A client often starts the server with no locale at all; paths and settings outside ASCII need a UTF-8 one.
case "${LC_ALL:-${LC_CTYPE:-${LANG:-}}}" in ""|C|POSIX) export LC_ALL=C.UTF-8 ;; esac
# The lock files are looked for beside this launcher when the working directory has none.
# shellcheck disable=SC2086
exec java -Xms8m -Xmx"${FSQL_MCP_HEAP:-1g}" -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xshare:auto \
  -Dfsql.mcp.dir="$HERE" ${FSQL_MCP_JAVA_OPTS:-} -cp "$SELF" com.fractalsqlabs.fractalsql.mcp.Main "$@"
exit 1   # not reached: the server's classes follow this line
