# SPDX-License-Identifier: Apache-2.0
# FractalSQL for Apache Druid: the MCP server, in Java (17 or newer, no other dependency). It talks to Druid over HTTP:
# the SQL API and the extension's /fractalsql endpoints.
#
# Build:    make
# Try it:   ./fractalsql-druid-mcp --list-tools
# Regenerate the locks and the manifest (after any tool-table change):
#   ./fractalsql-druid-mcp --write-schema-lock
#   ./fractalsql-druid-mcp --write-safety-annotations-lock
#   ./fractalsql-druid-mcp --write-manifest
#
# fractalsql-druid-mcp   one file that runs: a launcher script with the server's jar attached
#                        (FSQL_MCP_JAVA_OPTS adds JVM options)

JAVAC := javac --release 17 -encoding UTF-8 -Xlint:all -Werror
SRCS  := $(wildcard src/main/java/com/fractalsqlabs/fractalsql/mcp/*.java)
DATA  := $(wildcard src/main/resources/com/fractalsqlabs/fractalsql/mcp/*.json)

BIN := fractalsql-druid-mcp
JAR := build/$(BIN).jar

all: $(BIN)

# The vector-format check, and random mutation of what the server parses (SECS seconds for TARGET=jsonrpc or vectors).
TESTS := $(wildcard src/test/java/com/fractalsqlabs/fractalsql/mcp/*.java)
test-classes: $(JAR) $(TESTS)
	rm -rf build/test-classes && mkdir -p build/test-classes
	$(JAVAC) -cp build/classes -d build/test-classes $(TESTS)

probe: test-classes
	java -cp build/classes:build/test-classes com.fractalsqlabs.fractalsql.mcp.VectorProbe

SECS ?= 30
TARGET ?= jsonrpc
fuzz: test-classes
	cd build && java -Xmx512m -cp classes:test-classes com.fractalsqlabs.fractalsql.mcp.Fuzz $(TARGET) $(SECS) ../../tests/fuzz/corpus_mcp_$(TARGET) $(SEED)

$(JAR): $(SRCS) $(DATA)
	rm -rf build/classes && mkdir -p build/classes
	$(JAVAC) -d build/classes $(SRCS)
	cp -R src/main/resources/. build/classes/
	jar --create --file $@ -C build/classes .

# A jar is read from its end, so Java finds it after the script's text.
$(BIN): $(BIN).sh $(JAR)
	cat $(BIN).sh $(JAR) > $@.tmp
	chmod 755 $@.tmp
	mv $@.tmp $@

clean:
	rm -rf build $(BIN)

.PHONY: all clean test-classes probe fuzz
