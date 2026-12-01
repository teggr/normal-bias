#!/usr/bin/env bash
set -euo pipefail
repo_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo_dir"
if ! java -version 2>&1 | head -n 1 | grep -Eq 'version "21[.]'; then
    printf 'Select Java 21 for JAVA_HOME and PATH before building.\n' >&2
    exit 1
fi
if ! mvn -version | grep -Eq 'Java version: 21[.,]'; then
    printf 'Maven must also use Java 21; check JAVA_HOME.\n' >&2
    exit 1
fi
export MAVEN_OPTS="${MAVEN_OPTS:-} -Djava.awt.headless=true"
mvn -B -ntp clean verify
./client/build-web.sh
# Publish staging only after both builds pass; never copy data or private config.
stage_dir="$repo_dir/target/container"
rm -rf -- "$stage_dir"
mkdir -p "$stage_dir/web"
api_jars=(api/target/normal-bias-api-*.jar)
cli_jars=(cli/target/normal-bias-cli-*.jar)
[[ ${#api_jars[@]} == 1 && ${#cli_jars[@]} == 1 ]]
cp "${api_jars[0]}" "$stage_dir/api.jar"
cp "${cli_jars[0]}" "$stage_dir/uploader.jar"
cp -R client/target/web/. "$stage_dir/web/"
printf 'Container inputs ready in target/container. Build with: docker build -t teggr/normal-bias:VERSION .\n'
