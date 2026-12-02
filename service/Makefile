# SPDX-License-Identifier: Apache-2.0
# FractalSQL service build.
#
# build/jvm/fractalsqld.jar   the daemon, in Java: a separate process, so every
#                             function body runs here, never inside a Druid node
# build/jvm/<engine jar>      the engine it runs on, found through the daemon jar's Class-Path
# build/fractalsqld           starts the jar (FSQLD_JAVA_OPTS adds JVM options)
# build/fsqlctl               the daemon's command-line client (health, call, reload), in the same jar

BUILD   := build
GEN     := $(BUILD)/gen

ENGINE_JAR := libfractalsql-community-sovereign-java.jar
ENGINE     := ../include/common/$(ENGINE_JAR)
TABLE      := $(GEN)/java/com/fractalsqlabs/fractalsql/daemon/FunctionTable.java
CTL_NAMES  := $(GEN)/java/com/fractalsqlabs/fractalsql/ctl/FunctionNames.java
JVM_SRCS   := $(wildcard jvm/src/main/java/com/fractalsqlabs/fractalsql/daemon/*.java) \
              $(wildcard jvm/src/main/java/com/fractalsqlabs/fractalsql/core/*.java) \
              $(wildcard cli/src/com/fractalsqlabs/fractalsql/ctl/*.java)
JAVAC      := javac --release 17 -encoding UTF-8 -Xlint:all,-path -Werror
TESTS      := jvm/src/test/java/com/fractalsqlabs/fractalsql/daemon
TEST_CP    := $(BUILD)/jvm/classes:$(ENGINE):$(BUILD)/jvm/test-classes

.PHONY: all daemon jvm jvm-jar jvm-test jvm-test-classes jvm-fuzz verify-vendor clean

all: daemon $(BUILD)/fsqlctl

daemon: $(BUILD)/fractalsqld

jvm: jvm-jar

jvm-jar: $(BUILD)/jvm/fractalsqld.jar

$(TABLE) $(CTL_NAMES): protocol/functions.def scripts/gen_udf.py
	python3 scripts/gen_udf.py $(GEN)

$(BUILD):
	mkdir -p $(BUILD)

$(BUILD)/jvm:
	mkdir -p $@

# The vendored jars must be the ones include/common/.artifacts.sha256 names; checked on every build.
verify-vendor:
	@python3 -I -c 'import hashlib, os, sys; os.chdir("../include/common"); bad = [n for d, n in (l.split() for l in open(".artifacts.sha256")) if hashlib.sha256(open(n, "rb").read()).hexdigest() != d]; sys.exit("include/common does not match .artifacts.sha256: " + ", ".join(bad) if bad else 0)'

$(BUILD)/jvm/fractalsqld.jar: $(JVM_SRCS) $(TABLE) $(CTL_NAMES) $(ENGINE) | $(BUILD)/jvm verify-vendor
	rm -rf $(BUILD)/jvm/classes && mkdir -p $(BUILD)/jvm/classes
	$(JAVAC) -cp $(ENGINE) -d $(BUILD)/jvm/classes $(JVM_SRCS) $(TABLE) $(CTL_NAMES)
	cp $(ENGINE) $(BUILD)/jvm/$(ENGINE_JAR)
	printf 'Class-Path: %s\n' $(ENGINE_JAR) > $(BUILD)/jvm/manifest.txt
	jar --create --file $@ --main-class com.fractalsqlabs.fractalsql.daemon.Fsqld --manifest $(BUILD)/jvm/manifest.txt \
	    -C $(BUILD)/jvm/classes .

$(BUILD)/fractalsqld: scripts/fractalsqld.sh $(BUILD)/jvm/fractalsqld.jar
	cp scripts/fractalsqld.sh $@
	chmod 755 $@

# The daemon's self-test (the parts that need no running server) and the random
# mutation of the text it parses (SECS seconds).
jvm-test-classes: jvm-jar
	rm -rf $(BUILD)/jvm/test-classes && mkdir -p $(BUILD)/jvm/test-classes
	$(JAVAC) -cp $(BUILD)/jvm/classes:$(ENGINE) -d $(BUILD)/jvm/test-classes $(TESTS)/SelfTest.java $(TESTS)/Fuzz.java

jvm-test: jvm-test-classes
	java -cp $(TEST_CP) com.fractalsqlabs.fractalsql.daemon.SelfTest

SECS ?= 30
jvm-fuzz: jvm-test-classes
	java -Xmx512m -cp $(TEST_CP) com.fractalsqlabs.fractalsql.daemon.Fuzz $(SECS) $(SEED)

$(BUILD)/fsqlctl: scripts/fsqlctl.sh $(BUILD)/jvm/fractalsqld.jar
	cp scripts/fsqlctl.sh $@
	chmod 755 $@

clean:
	rm -rf $(BUILD)
