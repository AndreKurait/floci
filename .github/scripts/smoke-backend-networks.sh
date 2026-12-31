#!/usr/bin/env bash
# Floci in a container keeps DSQL's trusted database, ElastiCache's and MemoryDB's Valkey backends, CodeArtifact's
# pypiserver, AppSync's GraphQL sidecar, ECR's backing registry, Neptune's Gremlin Server and AMP's Cortex each on an
# internal backend network that only Floci joins: the resource comes up, a workload on Floci's network or on Docker's default bridge
# does not reach the backend, the same probe on the backend network does, and nothing on the backend network reaches
# past it. Cortex's Alertmanager publishes an alert to Floci's SNS from there. Also prints whether a container on an
# internal network reaches the Docker host at the network's gateway (internal-bridge-gateway=...).
set -euo pipefail

image="${1:?Floci image is required}"
probe_image="${2:-postgres:16-alpine}"
valkey_image="${3:-valkey/valkey:8}"
pypi_image="${4:-pypiserver/pypiserver:v2.4.2}"
docker_socket="${DOCKER_HOST:-unix:///var/run/docker.sock}"
[[ "$docker_socket" == unix://* ]] || { echo "This smoke test requires a local Docker socket." >&2; exit 1; }
docker_socket="${docker_socket#unix://}"
namespace="floci-backend-smoke-$$"
parent="$namespace-server"
network="$namespace-network"
backend="floci-aws-$namespace-backend-dsql"
cache_backend="floci-aws-$namespace-backend-elasticache"
registry_backend="floci-aws-$namespace-backend-codeartifact"
graphql_backend="floci-aws-$namespace-backend-appsync"
memorydb_backend="floci-aws-$namespace-backend-memorydb"
ecr_backend="floci-aws-$namespace-backend-ecr"
neptune_backend="floci-aws-$namespace-backend-neptune"
aps_backend="floci-aws-$namespace-backend-aps"
work="$(mktemp -d)"
cluster=""
listener=""

footprint() {
    docker ps -aq --no-trunc | sort | sed 's/^/container /'
    docker network ls --no-trunc --format '{{.ID}}' | sort | sed 's/^/network /'
}
before="$(footprint)"

aws() {
    docker exec "$parent" aws "$@"
}

cleanup() {
    result=$?
    trap - EXIT
    set +e
    if (( result != 0 )); then
        docker logs "$parent" 2>&1 | tail -n 200
    fi
    if [[ -n "$listener" ]]; then
        kill "$listener" 2>/dev/null
        wait "$listener" 2>/dev/null
    fi
    if [[ -n "$cluster" ]]; then
        aws dsql delete-cluster --identifier "$cluster" >/dev/null
        deadline=$((SECONDS + 60))
        until [[ -z "$(docker ps -aq --filter "label=io.floci.resource-id=$cluster")" ]]; do
            (( SECONDS < deadline )) || break
            sleep 1
        done
    fi
    if docker inspect "$parent" >/dev/null 2>&1; then
        docker stop --time 70 "$parent" >/dev/null
        docker rm -v "$parent" >/dev/null
    fi
    while read -r container; do
        if [[ -n "$container" ]]; then
            echo "Normal shutdown left a managed container: $container" >&2
            docker rm -fv "$container" >/dev/null
            result=1
        fi
    done < <(docker ps -aq --filter "label=floci_namespace=$namespace")
    for left in "$backend" "$cache_backend" "$registry_backend" "$graphql_backend" "$memorydb_backend" "$ecr_backend" \
            "$neptune_backend" "$aps_backend"; do
        if docker network inspect "$left" >/dev/null 2>&1; then
            echo "Normal shutdown left the backend network $left" >&2
            docker network rm "$left" >/dev/null
            result=1
        fi
    done
    docker volume ls -q --filter "label=floci_namespace=$namespace" | xargs -r docker volume rm >/dev/null
    docker network rm "$network" >/dev/null 2>&1
    rm -rf "$work"
    if [[ "$(footprint)" != "$before" ]]; then
        echo "Docker resources did not return to their original state." >&2
        footprint >&2
        result=1
    fi
    exit "$result"
}
trap cleanup EXIT

# The exit status of a probe container of image $1 on network $2 (and $3 too, when set) running the rest of the
# arguments, with $PROBE_ENTRYPOINT as its entrypoint when that is set.
probe() {
    local image="$1" on="$2" also="$3" id status
    shift 3
    id="$(docker create --network "$on" ${PROBE_ENTRYPOINT:+--entrypoint "$PROBE_ENTRYPOINT"} "$image" "$@")"
    if [[ -n "$also" ]]; then
        docker network connect "$also" "$id"
    fi
    docker start "$id" >/dev/null
    status="$(docker wait "$id")"
    docker rm -f "$id" >/dev/null
    return "$status"
}

# Pulls image $1, over about two minutes when the registry answers badly.
fetch() {
    local attempt
    for attempt in 1 2 3 4 5; do
        if docker pull -q "$1" >/dev/null; then
            return 0
        fi
        (( attempt == 5 )) || sleep $((attempt * 12))
    done
    echo "Could not pull $1." >&2
    return 1
}

fetch "$probe_image"
fetch "$valkey_image"
fetch "$pypi_image"
# What Floci starts below, as its settings name it, so that a registry's bad minute is not taken for a fault of Floci.
settings="$(dirname "${BASH_SOURCE[0]}")/../../src/main/resources/application.yml"
for repository in postgres valkey/valkey pypiserver/pypiserver floci/floci-sidecar-graphql registry \
        tinkerpop/gremlin-server quay.io/cortexproject/cortex; do
    references="$(sed -n "s#^.*image: \"\($repository:[^\"]*\)\".*#\1#p" "$settings" | sort -u)"
    [[ -n "$references" ]] || { echo "No image of $repository in $settings." >&2; exit 1; }
    while read -r reference; do
        fetch "$reference"
    done <<< "$references"
done
python3 "$(dirname "${BASH_SOURCE[0]}")/pull_image.py" "$image"
docker network create "$network" >/dev/null
docker run --detach --name "$parent" --network "$network" \
    --volume "$docker_socket:/var/run/docker.sock" \
    --env "FLOCI_DOCKER_RESOURCE_NAMESPACE=$namespace" \
    --env "FLOCI_SERVICES_ECR_KEEP_RUNNING_ON_SHUTDOWN=false" \
    "$image" >/dev/null
deadline=$((SECONDS + 90))
until [[ "$(docker inspect --format '{{.State.Health.Status}}' "$parent")" == healthy ]]; do
    (( SECONDS < deadline )) || { echo "Floci did not become healthy." >&2; exit 1; }
    sleep 1
done

cluster="$(aws dsql create-cluster --no-deletion-protection-enabled --query identifier --output text)"
deadline=$((SECONDS + 180))
# ACTIVE only once Floci has reached the database over the backend network and set it up.
until [[ "$(aws dsql get-cluster --identifier "$cluster" --query status --output text)" == ACTIVE ]]; do
    (( SECONDS < deadline )) || { echo "The DSQL cluster did not become ACTIVE." >&2; exit 1; }
    sleep 2
done

[[ "$(docker network inspect --format '{{.Internal}}' "$backend")" == true ]] \
    || { echo "$backend is not internal." >&2; exit 1; }
database="$(docker ps -q --filter "label=io.floci.resource-id=$cluster")"
[[ -n "$database" ]] || { echo "No database container for $cluster." >&2; exit 1; }
[[ "$(docker inspect "$database" | jq -r '.[0].NetworkSettings.Networks | keys | join(",")')" == "$backend" ]] \
    || { echo "The database is not on $backend alone." >&2; exit 1; }
[[ "$(docker inspect "$database" | jq -r '[.[0].NetworkSettings.Ports // {} | .[] | select(. != null) | .[]] | length')" == 0 ]] \
    || { echo "The database publishes a port." >&2; exit 1; }
docker inspect "$parent" | jq -e --arg backend "$backend" '.[0].NetworkSettings.Networks | has($backend)' >/dev/null \
    || { echo "Floci did not join $backend." >&2; exit 1; }

address="$(docker inspect "$database" | jq -r --arg backend "$backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
floci_address="$(docker inspect "$parent" | jq -r --arg network "$network" '.[0].NetworkSettings.Networks[$network].IPAddress')"
ready=(pg_isready -h "$address" -p 5432 -t 5)
if probe "$probe_image" "$network" "" "${ready[@]}"; then
    echo "A workload on Floci's network reached the database at $address." >&2
    exit 1
fi
if probe "$probe_image" bridge "" "${ready[@]}"; then
    echo "A workload on Docker's default bridge reached the database at $address." >&2
    exit 1
fi
probe "$probe_image" "$network" "$backend" "${ready[@]}" || { echo "The control probe on $backend did not reach the database." >&2; exit 1; }
if probe "$probe_image" "$backend" "" wget -q -T 3 -O /dev/null "http://$floci_address:4566/_floci/health"; then
    echo "A container on $backend reached Floci's own network at $floci_address." >&2
    exit 1
fi
if probe "$probe_image" "$backend" "" wget -q -T 3 -O /dev/null "http://1.1.1.1/"; then
    echo "A container on $backend reached past the Docker host." >&2
    exit 1
fi

gateway="$(docker network inspect --format '{{(index .IPAM.Config 0).Gateway}}' "$backend")"
# A listener of the host's own on the gateway address alone, on a port the kernel picks: it prints the port, then
# whether a connection came. It prints no-host-address when the host has no address on the bridge.
python3 - "$gateway" > "$work/listener.out" 2>&1 <<'PY' &
import errno
import socket
import sys

server = socket.socket()
try:
    server.bind((sys.argv[1], 0))
except OSError as e:
    print("no-host-address" if e.errno == errno.EADDRNOTAVAIL else "bind-failed-" + str(e.errno), flush=True)
    sys.exit(0)
server.listen(1)
print(server.getsockname()[1], flush=True)
server.settimeout(20)
try:
    connection, _ = server.accept()
    connection.close()
    print("reachable", flush=True)
except socket.timeout:
    print("unreachable", flush=True)
PY
listener=$!
deadline=$((SECONDS + 10))
until [[ -s "$work/listener.out" ]]; do
    (( SECONDS < deadline )) || { echo "The gateway listener did not start." >&2; exit 1; }
    sleep 0.2
done
port="$(head -n 1 "$work/listener.out")"
if [[ "$port" =~ ^[0-9]+$ ]]; then
    probe "$probe_image" "$backend" "" wget -q -T 3 -O /dev/null "http://$gateway:$port/" || true
fi
wait "$listener" || true
listener=""
reach="$(tail -n 1 "$work/listener.out")"
echo "internal-bridge-gateway=$reach"

group=smoke-backend-network
# Created only once Floci's own probe of the backend answered PONG: over the backend network.
[[ "$(aws elasticache create-replication-group --replication-group-id "$group" \
    --replication-group-description "Backend network smoke" --engine valkey --cache-node-type cache.t4g.micro \
    --num-cache-clusters 1 --query ReplicationGroup.Status --output text)" == available ]] \
    || { echo "The ElastiCache replication group did not become available." >&2; exit 1; }
[[ "$(docker network inspect --format '{{.Internal}}' "$cache_backend")" == true ]] \
    || { echo "$cache_backend is not internal." >&2; exit 1; }
cache="$(docker ps -q --filter "label=io.floci.service=elasticache" --filter "label=io.floci.resource-id=$group")"
[[ -n "$cache" ]] || { echo "No backend container for $group." >&2; exit 1; }
[[ "$(docker inspect "$cache" | jq -r '.[0].NetworkSettings.Networks | keys | join(",")')" == "$cache_backend" ]] \
    || { echo "The cache backend is not on $cache_backend alone." >&2; exit 1; }
[[ "$(docker inspect "$cache" | jq -r '[.[0].NetworkSettings.Ports // {} | .[] | select(. != null) | .[]] | length')" == 0 ]] \
    || { echo "The cache backend publishes a port." >&2; exit 1; }
cache_address="$(docker inspect "$cache" | jq -r --arg backend "$cache_backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
ping=(sh -c 'timeout 5 valkey-cli -h "$0" -p 6379 PING | grep -qx PONG' "$cache_address")
if probe "$valkey_image" "$network" "" "${ping[@]}"; then
    echo "A workload on Floci's network reached the cache backend at $cache_address." >&2
    exit 1
fi
probe "$valkey_image" "$network" "$cache_backend" "${ping[@]}" \
    || { echo "The control probe on $cache_backend did not reach the cache backend." >&2; exit 1; }


aws codeartifact create-domain --domain smoke-domain >/dev/null
aws codeartifact create-repository --domain smoke-domain --repository smoke-repo >/dev/null
token="$(aws codeartifact get-authorization-token --domain smoke-domain --query authorizationToken --output text)"
# pypiserver's own 404 for a package it does not hold, answered once Floci started the sidecar and reached it over
# the backend network; one it could not reach would be a 5xx.
status="$(docker exec --env "TOKEN=$token" "$parent" python3 -c '
import os, urllib.error, urllib.request
request = urllib.request.Request("http://localhost:4566/codeartifact/pypi/smoke-domain/smoke-repo/simple/absent/",
                                 headers={"Authorization": "Bearer " + os.environ["TOKEN"]})
try:
    print(urllib.request.urlopen(request, timeout=60).status)
except urllib.error.HTTPError as e:
    print(e.code)
')"
[[ "$status" == 404 ]] || { echo "CodeArtifact's pypi read answered $status, not pypiserver's 404." >&2; exit 1; }
[[ "$(docker network inspect --format '{{.Internal}}' "$registry_backend")" == true ]] \
    || { echo "$registry_backend is not internal." >&2; exit 1; }
registry="$(docker ps -q --filter "label=io.floci.backend-network=codeartifact" --filter "name=$namespace")"
[[ -n "$registry" && "$(wc -l <<< "$registry")" == 1 ]] || { echo "Expected one registry container." >&2; exit 1; }
[[ "$(docker inspect "$registry" | jq -r '.[0].NetworkSettings.Networks | keys | join(",")')" == "$registry_backend" ]] \
    || { echo "The registry is not on $registry_backend alone." >&2; exit 1; }
[[ "$(docker inspect "$registry" | jq -r '[.[0].NetworkSettings.Ports // {} | .[] | select(. != null) | .[]] | length')" == 0 ]] \
    || { echo "The registry publishes a port." >&2; exit 1; }
registry_address="$(docker inspect "$registry" | jq -r --arg backend "$registry_backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
fetch=(-c 'import sys, urllib.request; urllib.request.urlopen("http://%s:8080/" % sys.argv[1], timeout=5)' "$registry_address")
if PROBE_ENTRYPOINT=python probe "$pypi_image" "$network" "" "${fetch[@]}"; then
    echo "A workload on Floci's network reached the registry at $registry_address." >&2
    exit 1
fi
PROBE_ENTRYPOINT=python probe "$pypi_image" "$network" "$registry_backend" "${fetch[@]}" \
    || { echo "The control probe on $registry_backend did not reach the registry." >&2; exit 1; }


api="$(aws appsync create-graphql-api --name smoke-api --authentication-type API_KEY --query graphqlApi.apiId --output text)"
# The image's AWS CLI v1 takes a blob argument as its text.
aws appsync start-schema-creation --api-id "$api" --definition 'type Query { hello: String }' >/dev/null
deadline=$((SECONDS + 120))
# SUCCESS only once Floci started the GraphQL sidecar and had it parse the schema: over the backend network.
until [[ "$(aws appsync get-schema-creation-status --api-id "$api" --query status --output text)" == SUCCESS ]]; do
    (( SECONDS < deadline )) || { echo "AppSync's schema creation did not succeed." >&2; exit 1; }
    sleep 2
done
[[ "$(docker network inspect --format '{{.Internal}}' "$graphql_backend")" == true ]] \
    || { echo "$graphql_backend is not internal." >&2; exit 1; }
graphql="$(docker ps -q --filter "label=io.floci.backend-network=appsync" --filter "name=$namespace")"
[[ -n "$graphql" && "$(wc -l <<< "$graphql")" == 1 ]] || { echo "Expected one GraphQL sidecar." >&2; exit 1; }
[[ "$(docker inspect "$graphql" | jq -r '.[0].NetworkSettings.Networks | keys | join(",")')" == "$graphql_backend" ]] \
    || { echo "The GraphQL sidecar is not on $graphql_backend alone." >&2; exit 1; }
[[ "$(docker inspect "$graphql" | jq -r '[.[0].NetworkSettings.Ports // {} | .[] | select(. != null) | .[]] | length')" == 0 ]] \
    || { echo "The GraphQL sidecar publishes a port." >&2; exit 1; }
graphql_address="$(docker inspect "$graphql" | jq -r --arg backend "$graphql_backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
if probe "$probe_image" "$network" "" wget -q -T 3 -O /dev/null "http://$graphql_address:8181/health"; then
    echo "A workload on Floci's network reached the GraphQL sidecar at $graphql_address." >&2
    exit 1
fi
probe "$probe_image" "$network" "$graphql_backend" wget -q -T 3 -O /dev/null "http://$graphql_address:8181/health" \
    || { echo "The control probe on $graphql_backend did not reach the GraphQL sidecar." >&2; exit 1; }
# The sidecar's resolver callbacks go to Floci's own address on the backend network.
floci_graphql_address="$(docker inspect "$parent" | jq -r --arg backend "$graphql_backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
probe "$probe_image" "$graphql_backend" "" wget -q -T 3 -O /dev/null "http://$floci_graphql_address:4566/_floci/health" \
    || { echo "A container on $graphql_backend did not reach Floci's API at $floci_graphql_address." >&2; exit 1; }


# Available only once Floci's own probe of the backend answered PONG: over the backend network.
[[ "$(aws memorydb create-cluster --cluster-name smoke-memorydb --node-type db.t4g.small --acl-name open-access \
    --query Cluster.Status --output text)" == available ]] \
    || { echo "The MemoryDB cluster did not become available." >&2; exit 1; }
[[ "$(docker network inspect --format '{{.Internal}}' "$memorydb_backend")" == true ]] \
    || { echo "$memorydb_backend is not internal." >&2; exit 1; }
memorydb="$(docker ps -q --filter "label=io.floci.backend-network=memorydb" --filter "name=$namespace")"
[[ -n "$memorydb" && "$(wc -l <<< "$memorydb")" == 1 ]] || { echo "Expected one MemoryDB backend." >&2; exit 1; }
[[ "$(docker inspect "$memorydb" | jq -r '.[0].NetworkSettings.Networks | keys | join(",")')" == "$memorydb_backend" ]] \
    || { echo "The MemoryDB backend is not on $memorydb_backend alone." >&2; exit 1; }
[[ "$(docker inspect "$memorydb" | jq -r '[.[0].NetworkSettings.Ports // {} | .[] | select(. != null) | .[]] | length')" == 0 ]] \
    || { echo "The MemoryDB backend publishes a port." >&2; exit 1; }
memorydb_address="$(docker inspect "$memorydb" | jq -r --arg backend "$memorydb_backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
ping=(sh -c 'timeout 5 valkey-cli -h "$0" -p 6379 PING | grep -qx PONG' "$memorydb_address")
if probe "$valkey_image" "$network" "" "${ping[@]}"; then
    echo "A workload on Floci's network reached the MemoryDB backend at $memorydb_address." >&2
    exit 1
fi
probe "$valkey_image" "$network" "$memorydb_backend" "${ping[@]}" \
    || { echo "The control probe on $memorydb_backend did not reach the MemoryDB backend." >&2; exit 1; }

# ECR: Floci's own push and pull, through its registry data plane, still work; the backing registry they reach sits
# alone on an internal backend network and publishes nothing; a workload on Floci's network cannot reach it, and one
# on the backend network is refused without Floci's credential.
aws ecr create-repository --repository-name smoke/app >/dev/null
pushed="$(docker exec "$parent" python3 -c '
import hashlib, json, urllib.request
base = "http://localhost:4566/v2/000000000000/us-east-1/smoke/app"
def send(method, url, body=None, headers=None):
    request = urllib.request.Request(url, data=body, method=method, headers=headers or {})
    return urllib.request.urlopen(request, timeout=60)
config = json.dumps({"architecture": "amd64", "os": "linux"}).encode()
config_digest = "sha256:" + hashlib.sha256(config).hexdigest()
upload = send("POST", base + "/blobs/uploads/", b"").headers["Location"]
if upload.startswith("/"):
    upload = "http://localhost:4566" + upload
send("PUT", upload + ("&" if "?" in upload else "?") + "digest=" + config_digest, config,
     {"Content-Type": "application/octet-stream"})
media = "application/vnd.docker.distribution.manifest.v2+json"
manifest = json.dumps({"schemaVersion": 2, "mediaType": media, "layers": [], "config": {
    "mediaType": "application/vnd.docker.container.image.v1+json", "size": len(config), "digest": config_digest}}).encode()
send("PUT", base + "/manifests/latest", manifest, {"Content-Type": media})
pulled = send("GET", base + "/manifests/latest", headers={"Accept": media})
print("ok" if pulled.read() == manifest else "different")
')"
[[ "$pushed" == ok ]] || { echo "Floci's own push and pull through its registry data plane failed: $pushed" >&2; exit 1; }
[[ "$(docker network inspect --format '{{.Internal}}' "$ecr_backend")" == true ]] \
    || { echo "$ecr_backend is not internal." >&2; exit 1; }
ecr_registry="$(docker ps -q --filter "label=io.floci.backend-network=ecr" --filter "name=$namespace")"
[[ -n "$ecr_registry" && "$(wc -l <<< "$ecr_registry")" == 1 ]] \
    || { echo "Expected one ECR registry container." >&2; exit 1; }
[[ "$(docker inspect "$ecr_registry" | jq -r '.[0].NetworkSettings.Networks | keys | join(",")')" == "$ecr_backend" ]] \
    || { echo "The ECR registry is not on $ecr_backend alone." >&2; exit 1; }
[[ "$(docker inspect "$ecr_registry" | jq -r '[.[0].NetworkSettings.Ports // {} | .[] | select(. != null) | .[]] | length')" == 0 ]] \
    || { echo "The ECR registry publishes a port." >&2; exit 1; }
docker inspect "$parent" | jq -e --arg backend "$ecr_backend" '.[0].NetworkSettings.Networks | has($backend)' >/dev/null \
    || { echo "Floci did not join $ecr_backend." >&2; exit 1; }
ecr_address="$(docker inspect "$ecr_registry" | jq -r --arg backend "$ecr_backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
# 0 for an upload started, 41 for the registry's 401, 1 for anything else, such as no route to it.
start_upload=(sh -c 'out=$(wget -q -T 3 -O /dev/null --post-data= "$0" 2>&1) && exit 0; case "$out" in *401*) exit 41;; esac; exit 1'
    "http://$ecr_address:5000/v2/000000000000/us-east-1/probe/blobs/uploads/")
status=0
probe "$probe_image" "$network" "" "${start_upload[@]}" || status=$?
(( status != 0 )) || { echo "A workload on Floci's network started an upload on the ECR registry at $ecr_address." >&2; exit 1; }
(( status != 41 )) || { echo "A workload on Floci's network reached the ECR registry at $ecr_address." >&2; exit 1; }
# The control: on the backend network the registry is reached, and refuses an upload without Floci's credential.
status=0
probe "$probe_image" "$network" "$ecr_backend" "${start_upload[@]}" || status=$?
(( status == 41 )) || { echo "The ECR registry on $ecr_backend did not refuse an upload without Floci's credential ($status)." >&2; exit 1; }


# Available only once Floci's own probe of Gremlin Server answered: over the backend network.
[[ "$(aws neptune create-db-cluster --db-cluster-identifier smoke-neptune --engine neptune \
    --query DBCluster.Status --output text)" == available ]] \
    || { echo "The Neptune cluster did not become available." >&2; exit 1; }
[[ "$(docker network inspect --format '{{.Internal}}' "$neptune_backend")" == true ]] \
    || { echo "$neptune_backend is not internal." >&2; exit 1; }
gremlin="$(docker ps -q --filter "label=io.floci.backend-network=neptune" --filter "name=$namespace")"
[[ -n "$gremlin" && "$(wc -l <<< "$gremlin")" == 1 ]] || { echo "Expected one Neptune backend." >&2; exit 1; }
[[ "$(docker inspect "$gremlin" | jq -r '.[0].NetworkSettings.Networks | keys | join(",")')" == "$neptune_backend" ]] \
    || { echo "The Neptune backend is not on $neptune_backend alone." >&2; exit 1; }
[[ "$(docker inspect "$gremlin" | jq -r '[.[0].NetworkSettings.Ports // {} | .[] | select(. != null) | .[]] | length')" == 0 ]] \
    || { echo "The Neptune backend publishes a port." >&2; exit 1; }
gremlin_address="$(docker inspect "$gremlin" | jq -r --arg backend "$neptune_backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
# Gremlin Server answers a plain GET /gremlin with HTTP 400: any HTTP answer means it was reached.
answered=(sh -c 'wget -T 5 -O /dev/null "http://$0:8182/gremlin" 2>&1 | grep -q "HTTP/1"' "$gremlin_address")
if probe "$probe_image" "$network" "" "${answered[@]}"; then
    echo "A workload on Floci's network reached the Neptune backend at $gremlin_address." >&2
    exit 1
fi
probe "$probe_image" "$network" "$neptune_backend" "${answered[@]}" \
    || { echo "The control probe on $neptune_backend did not reach the Neptune backend." >&2; exit 1; }

# AMP: a query signed for aps reaches Cortex through Floci's data plane, which starts it; Cortex sits alone on an
# internal backend network and publishes nothing; a workload on Floci's network does not reach it, and the same
# request on the backend network does.
workspace="$(aws amp create-workspace --query workspaceId --output text)"
queried="$(docker exec "$parent" python3 -c '
import sys, urllib.request
from botocore.auth import SigV4Auth
from botocore.awsrequest import AWSRequest
from botocore.credentials import Credentials
url = "http://localhost:4566/workspaces/" + sys.argv[1] + "/api/v1/query?query=up"
signed = AWSRequest(method="GET", url=url)
SigV4Auth(Credentials("test", "test"), "aps", "us-east-1").add_auth(signed)
print(urllib.request.urlopen(urllib.request.Request(url, headers=dict(signed.headers)), timeout=300).status)
' "$workspace")"
[[ "$queried" == 200 ]] || { echo "A signed query did not reach Cortex: $queried" >&2; exit 1; }
[[ "$(docker network inspect --format '{{.Internal}}' "$aps_backend")" == true ]] \
    || { echo "$aps_backend is not internal." >&2; exit 1; }
cortex="$(docker ps -q --filter "label=io.floci.backend-network=aps" --filter "name=$namespace")"
[[ -n "$cortex" && "$(wc -l <<< "$cortex")" == 1 ]] || { echo "Expected one Cortex container." >&2; exit 1; }
[[ "$(docker inspect "$cortex" | jq -r '.[0].NetworkSettings.Networks | keys | join(",")')" == "$aps_backend" ]] \
    || { echo "Cortex is not on $aps_backend alone." >&2; exit 1; }
[[ "$(docker inspect "$cortex" | jq -r '[.[0].NetworkSettings.Ports // {} | .[] | select(. != null) | .[]] | length')" == 0 ]] \
    || { echo "Cortex publishes a port." >&2; exit 1; }
docker inspect "$parent" | jq -e --arg backend "$aps_backend" '.[0].NetworkSettings.Networks | has($backend)' >/dev/null \
    || { echo "Floci did not join $aps_backend." >&2; exit 1; }
cortex_address="$(docker inspect "$cortex" | jq -r --arg backend "$aps_backend" '.[0].NetworkSettings.Networks[$backend].IPAddress')"
# Cortex answers a path it does not serve with HTTP 404: any HTTP answer means it was reached.
answered=(sh -c 'wget -T 5 -O /dev/null "http://$0:9009/floci-probe" 2>&1 | grep -q "HTTP/1"' "$cortex_address")
if probe "$probe_image" "$network" "" "${answered[@]}"; then
    echo "A workload on Floci's network reached Cortex at $cortex_address." >&2
    exit 1
fi
probe "$probe_image" "$network" "$aps_backend" "${answered[@]}" \
    || { echo "The control probe on $aps_backend did not reach Cortex." >&2; exit 1; }
# An alert that always fires reaches Floci's SNS: Cortex's Alertmanager, with no resolver of Floci's and nothing past
# its internal network, publishes to Floci's own address on it, and SNS delivers the notification to a queue.
topic="$(aws sns create-topic --name smoke-alerts --query TopicArn --output text)"
queue="$(aws sqs create-queue --queue-name smoke-alerts --query QueueUrl --output text)"
queue_arn="$(aws sqs get-queue-attributes --queue-url "$queue" --attribute-names QueueArn \
    --query Attributes.QueueArn --output text)"
aws sns subscribe --topic-arn "$topic" --protocol sqs --notification-endpoint "$queue_arn" >/dev/null
# The image's AWS CLI v1 takes a blob argument as its text. 30 seconds is the least AMP's quota allows a rule group.
aws amp create-rule-groups-namespace --workspace-id "$workspace" --name smoke --data '
groups:
  - name: smoke
    interval: 30s
    rules:
      - alert: FlociSmokeAlert
        expr: vector(1)
' >/dev/null
aws amp create-alert-manager-definition --workspace-id "$workspace" --data "
alertmanager_config: |
  route:
    receiver: sns
    group_wait: 1s
    group_interval: 1s
    repeat_interval: 1h
  receivers:
    - name: sns
      sns_configs:
        - topic_arn: $topic
          message: floci-smoke-alert
          sigv4:
            region: us-east-1
" >/dev/null
deadline=$((SECONDS + 300))
until [[ "$(aws sqs receive-message --queue-url "$queue" --wait-time-seconds 10 --query 'Messages[0].Body' \
        --output text)" == *floci-smoke-alert* ]]; do
    if (( SECONDS >= deadline )); then
        echo "No alert from Cortex reached Floci's SNS." >&2
        docker logs "$cortex" 2>&1 | tail -n 50 >&2
        exit 1
    fi
done

echo "DSQL's, ElastiCache's, CodeArtifact's, AppSync's, MemoryDB's, ECR's, Neptune's and AMP's backends stayed on internal backend networks: Floci reached them, workloads did not, and Cortex's alert reached Floci's SNS."
