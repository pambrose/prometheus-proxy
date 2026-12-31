#!/usr/bin/env bash
# Checks what a Maven build that embeds the agent gets from the published POM, with the Maven project beside this
# script. `make consumer-check` publishes this checkout to the local Maven repository at a throwaway version, then runs
# this with that version. For a project that depends only on com.pambrose:prometheus-proxy, it checks that:
#
#   - Jackson, every netty-tcnative artifact (the per-platform natives included), and Netty resolve at the versions
#     gradle/libs.versions.toml pins, where Maven's own resolution picked older ones (November 2026 review, #21);
#   - the agent's POM names every module of gRPC and Netty it brings, netty-codec too, at the catalog's version, since a
#     library the app lists before the agent gives it an older version of each one left out, and its calls fail;
#   - protobuf-java, protobuf-java-util, and protobuf-kotlin resolve at the catalog's version, which is ahead of the 3.x
#     grpc depends on: the code protoc generates needs a 4.x runtime, and without the pins Maven chose between the two
#     majors by declaration order;
#   - kotlin-reflect resolves at the version held back for the app's kotlin-stdlib, and no WebJar resolves, as the
#     library holds the dashboards' htmx itself, so an app's own htmx is the app's;
#   - every module of the Prometheus Java client resolves at the catalog's version, one release, as the agent's own
#     build aligns them through the client's BOM, which Maven doesn't import from the POM, and the registry model and
#     the text formats, which a registry the agent serves in-process needs, are among them;
#   - Logback isn't on the classpath, which would displace the host application's own SLF4J provider (November 23
#     review, #9), nor does any jar carry a Logback config, which would replace the host's own (#19), and the library
#     jar still carries reference.conf;
#   - the docs site's embedded-agent examples compile (#20).
#
# Then, for a Ktor app that adds com.pambrose:prometheus-proxy-ktor (the pom's ktor profile), that every Ktor module
# resolves at the catalog's version, as the agent, which runs Ktor itself, needs, that Logback doesn't, and that the
# docs site's Ktor plugin examples compile; and that in a Gradle app on an older Ktor (older-ktor/), the plugin, or the
# agent without it, raises every Ktor module.
#
# And for a Spring Boot app that adds com.pambrose:prometheus-proxy-spring-boot-starter (the spring-boot-starter
# profile), that Logback doesn't resolve either, where it would displace a provider such as Log4j2, as Spring Boot's
# own logging starter swaps it out for.
#
# Last, it builds and runs a Maven app that lists other libraries before the agent (older-libraries/), whose versions
# Maven then takes: Micrometer 1.16, OkHttp 5, and the oldest protobuf-java the agent runs on.
#
# Every check runs, and the ones that failed are listed at the end. The reports Maven writes, the resolved
# dependencies and the classpath, are left in build/consumer-check.

set -euo pipefail

version="${1:?usage: check.sh <the prometheus-proxy version published to the local Maven repository>}"
root="$(cd "$(dirname "$0")/../.." && pwd)"
catalog="$root/gradle/libs.versions.toml"
out="$root/build/consumer-check"

catalog_version() {
  local v
  v="$(sed -n "s/^$1 = \"\(.*\)\"/\1/p" "$catalog")"
  [ -n "$v" ] || { echo "ERROR: no $1 version in $catalog" >&2; exit 1; }
  echo "$v"
}

jackson="$(catalog_version jackson)"
jackson_annotations="$(catalog_version jacksonAnnotations)"
tcnative="$(catalog_version tcnative)"
netty="$(catalog_version netty)"
grpc="$(catalog_version grpc)"
protobuf="$(catalog_version protobufJava)"
protoc="$(catalog_version protoc)"
kotlin="$(catalog_version kotlin)"
kotlin_reflect="$(catalog_version kotlinReflect)"
prometheus_metrics="$(catalog_version prometheus)"
ktor="$(catalog_version ktor)"
micrometer="$(catalog_version micrometer)"

mvn=(mvn -B -q -f "$root/etc/consumer-check/pom.xml" "-Dprometheus-proxy.version=$version" "-Dkotlin.version=$kotlin" \
  "-Dktor.version=$ktor" "-Dmicrometer.version=$micrometer")

failed=()
fail() {
  echo "FAIL: $1" >&2
  failed+=("$1")
}

# Joins lines with spaces, for a one-line failure message, and indents them, for a listing.
joined() { paste -s -d ' ' -; }
indented() { sed 's/^/    /'; }

mkdir -p "$out"
deps="$out/dependencies.txt"
classpath="$out/classpath.txt"
rm -f "$deps" "$classpath"

echo "==> Resolving com.pambrose:prometheus-proxy:$version as a Maven consumer"
"${mvn[@]}" dependency:list dependency:build-classpath -Dsort=true "-DoutputFile=$deps" "-Dmdep.outputFile=$classpath"

# dependency:list writes one group:artifact:type[:classifier]:version:scope per line, followed by a module name. This
# prints those whose group matches the first argument as group:artifact[:classifier]:version, so a native jar's line
# is the only one with four fields. It reads the second argument's listing, or the agent's alone.
resolved() {
  awk -v group="$1" '
    NF && $1 ~ /:/ {
      n = split($1, f, ":")
      if (f[1] ~ group) print f[1] ":" f[2] (n == 6 ? ":" f[4] : "") ":" f[n - 1]
    }' "${2:-$deps}"
}

# The lines read whose version isn't the argument.
not_at() { awk -F: -v want="$1" '$NF != want'; }

# The library's jar, from the classpath.
library="$(tr ':' '\n' < "$classpath" | awk -v jar="/prometheus-proxy-$version.jar" \
  'substr($0, length($0) - length(jar) + 1) == jar')"

# The lines read whose module the agent's POM, installed beside its jar, doesn't name as a dependency of its own.
unnamed() {
  local pom="${library%.jar}.pom" line
  while IFS= read -r line; do
    grep -qF "<artifactId>$(cut -d: -f2 <<< "$line")</artifactId>" "$pom" || echo "$line"
  done
}

echo "==> Jackson: $jackson, and jackson-annotations $jackson_annotations"
jackson_resolved="$(resolved '^com[.]fasterxml[.]jackson')"
indented <<< "$jackson_resolved"
for module in jackson-core jackson-databind jackson-annotations; do
  echo "$jackson_resolved" | awk -F: -v m="$module" '$2 == m { found = 1 } END { exit !found }' \
    || fail "Jackson: $module isn't resolved"
done
bad="$(echo "$jackson_resolved" | awk -F: -v core="$jackson" -v ann="$jackson_annotations" \
  '$NF != ($2 == "jackson-annotations" ? ann : core)' | joined)"
[ -z "$bad" ] || fail "Jackson isn't at $jackson (jackson-annotations $jackson_annotations): $bad"

echo "==> netty-tcnative: $tcnative"
tcnative_resolved="$(resolved '^io[.]netty$' | awk -F: '$2 ~ /^netty-tcnative/')"
indented <<< "$tcnative_resolved"
natives="$(echo "$tcnative_resolved" | awk -F: 'NF == 4' | wc -l | tr -d ' ')"
[ "$natives" -gt 0 ] || fail "netty-tcnative: no per-platform native jar is resolved"
bad="$(echo "$tcnative_resolved" | not_at "$tcnative" | joined)"
[ -z "$bad" ] || fail "netty-tcnative isn't at $tcnative on every platform: $bad"

echo "==> Netty: $netty"
netty_resolved="$(resolved '^io[.]netty$' | awk -F: '$2 !~ /^netty-tcnative/')"
bad="$(not_at "$netty" <<< "$netty_resolved" | joined)"
[ -z "$bad" ] || fail "Netty isn't at $netty: $bad"
grep -q '^io.netty:netty-codec:' <<< "$netty_resolved" ||
  fail "Netty: netty-codec isn't resolved, so another library's 4.1 one comes in beside netty-codec-base"
# netty-codec's own POM names these two at its version, and leaves out what they'd bring
bad="$(grep -vE ':netty-codec-(marshalling|protobuf):' <<< "$netty_resolved" | unnamed | joined)"
[ -z "$bad" ] || fail "Netty: the agent's POM doesn't name $bad"

echo "==> gRPC: $grpc"
grpc_resolved="$(resolved '^io[.]grpc$' | grep -v ':grpc-kotlin-stub:')"
indented <<< "$grpc_resolved"
bad="$(not_at "$grpc" <<< "$grpc_resolved" | joined)"
[ -z "$bad" ] || fail "gRPC isn't at $grpc in every module: $bad"
bad="$(unnamed <<< "$grpc_resolved" | joined)"
[ -z "$bad" ] || fail "gRPC: the agent's POM doesn't name $bad"

echo "==> Protobuf: $protobuf"
protobuf_resolved="$(resolved '^com[.]google[.]protobuf$')"
indented <<< "$protobuf_resolved"
for module in protobuf-java protobuf-java-util protobuf-kotlin; do
  echo "$protobuf_resolved" | awk -F: -v m="$module" '$2 == m { found = 1 } END { exit !found }' \
    || fail "Protobuf: $module isn't resolved"
done
bad="$(echo "$protobuf_resolved" | not_at "$protobuf" | joined)"
[ -z "$bad" ] || fail "Protobuf isn't at $protobuf: $bad"

echo "==> kotlin-reflect: $kotlin_reflect"
reflect_resolved="$(resolved '^org[.]jetbrains[.]kotlin$' | grep ':kotlin-reflect:' || true)"
[ "$reflect_resolved" = "org.jetbrains.kotlin:kotlin-reflect:$kotlin_reflect" ] ||
  fail "kotlin-reflect isn't at $kotlin_reflect: $reflect_resolved"

echo "==> WebJars: none"
webjars_resolved="$(resolved '^org[.]webjars')"
[ -z "$webjars_resolved" ] || fail "a WebJar is on the classpath, beside the app's own: $(joined <<< "$webjars_resolved")"

echo "==> Prometheus Java client: $prometheus_metrics"
prometheus_resolved="$(resolved '^io[.]prometheus$')"
indented <<< "$prometheus_resolved"
[ -n "$prometheus_resolved" ] || fail "Prometheus Java client: no module is resolved"
# The registry the agent's API takes, and the formats it writes one served in-process in: text, and the protobuf that
# carries native histograms, whose module common-utils brings, and without which the agent writes text instead
for module in prometheus-metrics-model prometheus-metrics-exposition-textformats prometheus-metrics-exposition-formats; do
  echo "$prometheus_resolved" | awk -F: -v m="$module" '$2 == m { found = 1 } END { exit !found }' \
    || fail "Prometheus Java client: $module isn't resolved"
done
bad="$(echo "$prometheus_resolved" | not_at "$prometheus_metrics" | joined)"
[ -z "$bad" ] || fail "the Prometheus Java client isn't at $prometheus_metrics in every module: $bad"

echo "==> Logback: neither it nor a config of its on the classpath"
logback_resolved="$(resolved '^ch[.]qos[.]logback$')"
[ -z "$logback_resolved" ] ||
  fail "Logback is on the classpath, which displaces the host's own SLF4J provider: $(joined <<< "$logback_resolved")"
# dependency:build-classpath ends the file without a newline, so read fails on the last jar's line, having read it.
while IFS= read -r jar || [ -n "$jar" ]; do
  [ -n "$jar" ] || continue
  configs="$(unzip -Z1 "$jar" 2>/dev/null | awk '/^logback(-test)?[.]xml$/' | joined)"
  [ -z "$configs" ] || fail "$(basename "$jar") carries $configs, which replaces the host's logging config"
done < <(tr ':' '\n' < "$classpath")
if [ -z "$library" ]; then
  fail "prometheus-proxy-$version.jar isn't on the classpath"
elif ! unzip -Z1 "$library" | awk '$0 == "reference.conf" { found = 1 } END { exit !found }'; then
  fail "prometheus-proxy-$version.jar has no reference.conf"
fi

echo "==> Compiling the docs site's embedded-agent examples"
# With the agent alone, as the checks above resolve it: the examples that serve a registry in-process need nothing more.
"${mvn[@]}" clean compile || fail "the embedded-agent examples don't compile against the published POM"

echo "==> The Ktor plugin, com.pambrose:prometheus-proxy-ktor:$version, with Ktor at $ktor"
ktor_deps="$out/ktor-dependencies.txt"
rm -f "$ktor_deps"
"${mvn[@]}" -Pktor dependency:list -Dsort=true "-DoutputFile=$ktor_deps"
ktor_resolved="$(resolved '^io[.]ktor$' "$ktor_deps")"
indented <<< "$ktor_resolved"
echo "$ktor_resolved" | awk -F: '$2 ~ /^ktor-server-core/ { found = 1 } END { exit !found }' \
  || fail "Ktor: ktor-server-core isn't resolved for the Ktor plugin"
bad="$(echo "$ktor_resolved" | not_at "$ktor" | joined)"
[ -z "$bad" ] || fail "Ktor isn't at $ktor in every module: $bad"
logback_resolved="$(resolved '^ch[.]qos[.]logback$' "$ktor_deps")"
[ -z "$logback_resolved" ] ||
  fail "Logback is on a Ktor app's classpath with the Ktor plugin: $(joined <<< "$logback_resolved")"
"${mvn[@]}" -Pktor clean compile || fail "the Ktor plugin's examples don't compile against the published POM"

echo "==> The agent, and the Ktor plugin, in a Gradle app on Ktor 3.3, which each raises to $ktor"
for artifact in prometheus-proxy prometheus-proxy-ktor; do
  "$root/gradlew" -q --no-configuration-cache --no-problems-report -p "$root/etc/consumer-check/older-ktor" \
    --project-cache-dir "$out/older-ktor" "-PagentArtifact=$artifact" "-PproxyVersion=$version" \
    "-PktorVersion=$ktor" ktorVersions ||
    fail "a Gradle app's older Ktor modules aren't raised to $ktor by $artifact"
done

echo "==> The Spring Boot starter, com.pambrose:prometheus-proxy-spring-boot-starter:$version"
starter_deps="$out/spring-boot-starter-dependencies.txt"
rm -f "$starter_deps"
"${mvn[@]}" -Pspring-boot-starter dependency:list -Dsort=true "-DoutputFile=$starter_deps"
resolved '^com[.]pambrose$' "$starter_deps" | indented
resolved '^com[.]pambrose$' "$starter_deps" |
  awk -F: '$2 == "prometheus-proxy-spring-boot-starter" { found = 1 } END { exit !found }' ||
  fail "the Spring Boot starter isn't resolved"
logback_resolved="$(resolved '^ch[.]qos[.]logback$' "$starter_deps")"
[ -z "$logback_resolved" ] ||
  fail "Logback is on a Spring Boot app's classpath with the starter: $(joined <<< "$logback_resolved")"

echo "==> A Maven app with Micrometer 1.16, OkHttp 5, and protobuf-java $protoc listed before the agent"
older_classpath="$out/older-libraries-classpath.txt"
rm -f "$older_classpath"
if mvn -B -q -f "$root/etc/consumer-check/older-libraries/pom.xml" "-Dprometheus-proxy.version=$version" \
  "-Dprometheus.version=$prometheus_metrics" "-Dprotoc.version=$protoc" \
  clean compile dependency:build-classpath "-Dmdep.outputFile=$older_classpath"; then
  "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$out/older-libraries/classes:$(cat "$older_classpath")" consumercheck.OlderLibraries ||
    fail "an app that lists Micrometer 1.16, OkHttp 5, and protobuf-java $protoc before the agent doesn't run with it"
else
  fail "the app that lists other libraries before the agent doesn't compile"
fi

if [ "${#failed[@]}" -gt 0 ]; then
  echo >&2
  echo "ERROR: the consumer check failed:" >&2
  printf '  %s\n' "${failed[@]}" >&2
  exit 1
fi
echo "Consumer check passed for com.pambrose:prometheus-proxy:$version"
