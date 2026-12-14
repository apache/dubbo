#!/usr/bin/env bash
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements. See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership. The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License. You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied. See the License for the
# specific language governing permissions and limitations
# under the License.

set -euo pipefail
cd "$(dirname "$0")"

revision() { sed -n 's:.*<revision>\([^<]*\)</revision>.*:\1:p' "$1"; }
version=$(revision pom.xml)
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[a-zA-Z0-9.-]+)?$ &&
   $version == "$(revision dubbo-dependencies-bom/pom.xml)" ]] || {
  echo "Align revision in pom.xml and dubbo-dependencies-bom/pom.xml" >&2
  exit 1
}
check_tag() {
  [[ ${1#dubbo-} == "$version" && $version != *SNAPSHOT* ]] || {
    echo "Use a non-snapshot revision and its matching X.Y.Z or dubbo-X.Y.Z tag" >&2
    exit 1
  }
}
if [[ ${GITHUB_REF_TYPE:-} == tag ]]; then check_tag "$GITHUB_REF_NAME"; fi

# The JDK 17+ mcp-demo profile does not opt out of deployment.
args=(-B -ntp -nsu '-Prelease,!mcp-demo,skip-spotless' -DskipTests -DskipIntegrationTests=true -Djacoco.skip=true)
mode=${1:-candidate}
case $mode in
  candidate)
    repo=$(mktemp -d)
    trap 'rm -rf "$repo"' EXIT
    ./mvnw "${args[@]}" -Dgpg.skip=true "-DaltDeploymentRepository=local-rc::file://$repo" clean deploy
    ;;
  stage)
    # Keep the release manager's signing key and ASF credentials off GitHub.
    check_tag "${2:-}"
    [[ $(git rev-parse HEAD) == "$(git rev-parse "refs/tags/$2^{commit}")" &&
       -z $(git status --porcelain) ]] || {
      echo "Staging requires a clean checkout of $2" >&2
      exit 1
    }
    ./mvnw "${args[@]}" -Dgpg.skip=false "-Dgpg.keyname=${SIGNING_KEY:?Use your ASF signing key fingerprint}" \
      -DaltDeploymentRepository=apache.releases.https::https://repository.apache.org/service/local/staging/deploy/maven2 clean deploy
    ;;
  *) echo "Usage: bash release.sh candidate | stage dubbo-X.Y.Z" >&2; exit 2 ;;
esac

out=target/release-candidate
mkdir -p "$out"
if [[ $mode == candidate ]]; then
  # Count only coordinates that Maven actually deployed, including POMs and BOMs.
  (cd "$repo/org/apache/dubbo" && for dir in */; do
    id=${dir%/}
    [[ -d "$id/$version" ]] || exit 1
    printf 'org.apache.dubbo:%s:%s\n' "$id" "$version"
  done) > "$out/maven-coordinates.txt"
  for id in dubbo dubbo-parent dubbo-bom dubbo-dependencies-bom dubbo-all-shaded dubbo-xds dubbo-maven-plugin; do
    grep -Fxq "org.apache.dubbo:$id:$version" "$out/maven-coordinates.txt"
  done
  if grep -E ':dubbo-(test|demo|core-spi|apache-release|dependencies-all)(-|:)' "$out/maven-coordinates.txt"; then
    echo "Unexpected public artifact" >&2
    exit 1
  fi
  wc -l "$out/maven-coordinates.txt"
  for id in dubbo-mcp dubbo dubbo-all-shaded; do
    docs=("$repo/org/apache/dubbo/$id/$version/"*-javadoc.jar)
    unzip -p "${docs[0]}" org/apache/dubbo/mcp/util/TypeSchemaUtils.html > /dev/null
  done
fi

for kind in src bin; do
  file="apache-dubbo-$version-$kind.zip"
  path="dubbo-distribution/dubbo-apache-release/target/$file"
  unzip -tq "$path"
  if [[ $kind == src ]]; then
    # Assembly scans the working tree. Reject ignored local build outputs.
    unzip -Z1 "$path" | sed -e '/\/$/d' -e 's,^[^/]*/,,' | LC_ALL=C sort > "$out/entries"
    git -c core.quotePath=false ls-files --cached --others --exclude-standard | LC_ALL=C sort > "$out/tracked"
    LC_ALL=C comm -23 "$out/entries" "$out/tracked" > "$out/untracked"
    if [[ -s $out/untracked ]]; then cat "$out/untracked" >&2; exit 1; fi
    rm "$out"/{entries,tracked,untracked}
  fi
  cp "$path" "$out/"
  (cd "$out" && shasum -a 512 "$file" > "$file.sha512")
  if [[ $mode == stage ]]; then
    gpg --verify "$path.asc" "$path"
    cp "$path.asc" "$out/"
  fi
done
echo "Inspect $out before the vote."
