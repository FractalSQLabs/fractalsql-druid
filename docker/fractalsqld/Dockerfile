# fractalsqld for Apache Druid: the reasoning, embedding and enterprise service.
#
# It runs on the same host as the Druid brokers and serves the FractalSQL extension over a
# Unix socket. The reasoning provider and the enterprise library live here, so
# the Druid image stays as it ships.
#
#   docker build -f docker/fractalsqld/Dockerfile -t fractalsqld:druid .
#
# The build context is the repository root.

# The daemon's JVM is independent of Druid's: 21 by default; 17 or 25 with --build-arg JAVA_VERSION=17 or 25.
#
# The licensed enterprise library is not part of the repository. Drop its jar, with its .sig, beside the community
# engine in include/common/ and this build picks it up; without it the tier stays off.
ARG JAVA_VERSION=21
FROM eclipse-temurin:${JAVA_VERSION}-jdk AS build
RUN apt-get update \
 && apt-get install -y --no-install-recommends make python3 \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY include/common ./include/common
COPY service ./service
RUN make -C service jvm
# The enterprise library and its signature, when they were dropped into include/common/. An empty directory otherwise.
RUN mkdir -p /out/enterprise \
 && cp include/common/libfractalsql-enterprise-sovereign-java.jar include/common/libfractalsql-enterprise-sovereign-java.jar.sig /out/enterprise/ 2>/dev/null; true

FROM eclipse-temurin:${JAVA_VERSION}-jre
# The daemon finds the engine jar beside its own.
COPY --from=build /src/service/build/jvm/fractalsqld.jar /src/service/build/jvm/libfractalsql-community-sovereign-java.jar /opt/fractalsql/
COPY include/common/fractalsql-reasoning-http.jar include/common/fractalsql-reasoning-http.jar.sig /opt/fractalsql/
# The enterprise library, when it was dropped beside the engine. The .sig must sit beside it.
COPY --from=build /out/enterprise/ /opt/fractalsql/enterprise/
COPY docker/fractalsqld/entrypoint.sh /usr/local/bin/fractalsqld-entrypoint
COPY packaging/common/fsqlctl.sh /usr/local/bin/fsqlctl
RUN chmod 0755 /usr/local/bin/fractalsqld-entrypoint /usr/local/bin/fsqlctl \
 && mkdir -p /run/fractalsql /var/lib/fractalsql /opt/fractalsql/enterprise \
 && chown 1000:1000 /run/fractalsql /var/lib/fractalsql
USER 1000:1000
ENTRYPOINT ["/usr/local/bin/fractalsqld-entrypoint"]
