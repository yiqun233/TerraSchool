#!/usr/bin/env bash
set -euo pipefail
: "${ACR_REGISTRY:?}" "${ACR_USERNAME:?}" "${ACR_PASSWORD:?}" "${TS_IMAGE_TAG:?}"
export DOCKER_CONFIG
DOCKER_CONFIG=$(mktemp -d)
trap 'rm -rf "$DOCKER_CONFIG"' EXIT
printf '%s' "$ACR_PASSWORD" | docker login "$ACR_REGISTRY" -u "$ACR_USERNAME" --password-stdin

if [[ $1 == package ]]; then
  [[ $SERVER_JOB =~ ^[0-9]+$ && $SERVER_SHA =~ ^[0-9a-f]{64}$ ]]
  jar=backend/applications/server/target/server-0.1.0-SNAPSHOT.jar
  mkdir -p "$(dirname "$jar")"
  curl -fsS --retry 2 --max-time 300 -H "JOB-TOKEN: $CI_JOB_TOKEN" \
    "$TS_PACKAGE_API/projects/$CI_PROJECT_ID/packages/generic/verified-server/$SERVER_JOB/server.jar" -o "$jar"
  echo "$SERVER_SHA  $jar" | sha256sum -c -
  test -s frontend/dist/index.html
  for service in backend web; do
    ref="$ACR_REGISTRY/${ACR_NAMESPACE:-teraschool}/$service:$TS_IMAGE_TAG"
    docker build --provenance=false --label "org.opencontainers.image.revision=$CI_COMMIT_SHA" \
      --build-arg "NGINX_IMAGE=${TS_IMAGE_NGINX_BUILD:-nginx:alpine}" \
      -f "deploy/$service.Dockerfile" -t "$ref" .
    docker push "$ref"
  done
elif [[ $1 == deploy ]]; then
  marker=/www/teraschool/test/.last-pipeline
  if [[ -f $marker ]] && (( CI_PIPELINE_ID < $(cat "$marker") )); then
    echo "拒绝较旧流水线覆盖测试环境" >&2
    exit 1
  fi
  export TS_PROJECT_NAME=teraschool-test
  bash deploy/test-deploy.sh
else
  exit 2
fi
