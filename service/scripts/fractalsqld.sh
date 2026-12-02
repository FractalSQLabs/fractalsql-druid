#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Starts the daemon built in this tree. FSQLD_JAVA_OPTS adds JVM options.
# The daemon replaces this shell, so the process that was started is the daemon.
# shellcheck disable=SC2086
exec java $FSQLD_JAVA_OPTS -jar "$(dirname "$0")/jvm/fractalsqld.jar" "$@"
