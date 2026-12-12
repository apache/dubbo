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

# Run inside an isolated test Pod. The registry is file-backed and all Istiod listeners use loopback.
root=${LRS_TEST_ROOT:-/tmp/dubbo-lrs}
host=echo.default.svc.cluster.local
mkdir -p "$root"
cd "$root"
umask 077
case "${1:-}" in
  setup)
    mkdir -p certs config proxy provider consumer
    openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=Dubbo-LRS-Test-CA \
      -keyout certs/ca.key -out certs/root-cert.pem >/dev/null 2>&1
    for identity in server client; do
      openssl req -newkey rsa:2048 -nodes -subj "/CN=$identity" \
        -keyout "certs/$identity.key" -out "certs/$identity.csr" >/dev/null 2>&1
      if [[ $identity == server ]]; then
        printf '%s\n' 'extendedKeyUsage=serverAuth' 'subjectAltName=DNS:localhost,IP:127.0.0.1,DNS:istiod.istio-system.svc' > certs/ext
      else
        printf '%s\n' 'extendedKeyUsage=clientAuth,serverAuth' 'subjectAltName=URI:spiffe://cluster.local/ns/default/sa/native-xds' > certs/ext
      fi
      openssl x509 -req -in "certs/$identity.csr" -CA certs/root-cert.pem -CAkey certs/ca.key \
        -CAcreateserial -days 1 -extfile certs/ext -out "certs/$identity.pem" >/dev/null 2>&1
    done
    ip=$(hostname -i | awk '{print $1}')
    cat > config/service.yaml <<EOF
apiVersion: networking.istio.io/v1alpha3
kind: ServiceEntry
metadata:
  name: echo
  namespace: default
spec:
  hosts: [$host]
  addresses: [240.0.0.9]
  location: MESH_INTERNAL
  resolution: STATIC
  ports:
  - {number: 7070, name: grpc-triple, protocol: GRPC}
  - {number: 7071, name: tcp-dubbo, protocol: TCP}
  endpoints:
  - address: $ip
    locality: test/zone/subzone
    ports: {grpc-triple: 17070, tcp-dubbo: 20880}
EOF
    cat > config/destination.yaml <<EOF
apiVersion: networking.istio.io/v1alpha3
kind: DestinationRule
metadata:
  name: echo
  namespace: default
spec:
  host: $host
  trafficPolicy:
    tls: {mode: DISABLE}
    connectionPool:
      http: {http2MaxRequests: 2}
EOF
    ;;
  istiod)
    export DUBBO_GRPC_LRS="${2:?specify true or false}"
    export ENABLE_CA_SERVER=false PILOT_ENABLE_AMBIENT=false PILOT_ENABLE_XDS_IDENTITY_CHECK=true
    exec "${LRS_ISTIOD:-/tmp/pilot-discovery}" discovery --registries= --configDir "$root/config" \
      --grpcAddr= --secureGRPCAddr=127.0.0.1:15012 --httpAddr=127.0.0.1:18080 \
      --httpsAddr= --monitoringAddr=127.0.0.1:15014 --profile=false \
      --caCertFile "$root/certs/root-cert.pem" --tlsCertFile "$root/certs/server.pem" --tlsKeyFile "$root/certs/server.key"
    ;;
  provider-agent|consumer-agent)
    role=${1%-agent}
    mkdir -p "$root/$1/proxy" "$root/$1/var/run/secrets/workload-spiffe-credentials"
    cd "$root/$1"
    credentials=var/run/secrets/workload-spiffe-credentials
    ln -sf "$root/certs/client.pem" "$credentials/cert-chain.pem"
    ln -sf "$root/certs/client.key" "$credentials/key.pem"
    ln -sf "$root/certs/root-cert.pem" "$credentials/root-cert.pem"
    status_port=15120
    [[ $role == provider ]] || status_port=15121
    export DUBBO_GRPC_LRS=true GRPC_XDS_BOOTSTRAP="$root/$role-bootstrap.json" DISABLE_ENVOY=true
    export POD_NAME="$role" POD_NAMESPACE=default SERVICE_ACCOUNT=native-xds ISTIO_META_GENERATOR=grpc
    export INSTANCE_IP="$(hostname -i | awk '{print $1}')"
    export FILE_MOUNTED_CERTS=true XDS_ROOT_CA="$root/certs/root-cert.pem"
    export PROXY_CONFIG="{\"discoveryAddress\":\"localhost:15012\",\"configPath\":\"$root/$1/proxy\",\"statusPort\":$status_port,\"proxyMetadata\":{\"ISTIO_META_TLS_CLIENT_CERT_CHAIN\":\"$root/certs/client.pem\",\"ISTIO_META_TLS_CLIENT_KEY\":\"$root/certs/client.key\",\"ISTIO_META_TLS_CLIENT_ROOT_CERT\":\"$root/certs/root-cert.pem\"}}"
    exec /tmp/pilot-agent proxy sidecar --domain default.svc.cluster.local
    ;;
  provider|consumer)
    export GRPC_XDS_BOOTSTRAP="$root/$1-bootstrap.json"
    # Metadata RPCs use the same CDS admission limit. Keep their periodic refresh
    # outside the measurement window while retaining initial metadata discovery.
    export NATIVE_XDS_METADATA_REFRESH=600000 NATIVE_XDS_METADATA_TTL=1200000
    export DUBBO_IP_TO_REGISTRY="$(hostname -i | awk '{print $1}')"
    identity=$host
    [[ $1 == consumer ]] || identity=lrs-backend
    exec java -Xmx512m -XX:ActiveProcessorCount=2 -cp "$root/application.jar:$root/lib/*" \
      org.apache.dubbo.xds.test.NativeXdsApplication "$1" "$identity" "$root/$1"
    ;;
  verify)
    script=$(realpath "$0")
    results="$root/results"
    mkdir "$results"
    children=()
    cleanup() {
      for pid in "${children[@]}"; do kill "$pid" 2>/dev/null || true; done
      [[ -z ${pilot:-} ]] || kill "$pilot" 2>/dev/null || true
      wait || true
    }
    trap cleanup EXIT
    start_pilot() {
      if [[ -n ${pilot:-} ]]; then kill "$pilot"; wait "$pilot" || true; fi
      bash "$script" istiod "$1" > "$root/istiod-$2.log" 2>&1 &
      pilot=$!
      for ((i=0; i<60; i++)); do
        kill -0 "$pilot" || return 1
        if curl -fsS --max-time 2 http://127.0.0.1:15014/metrics -o /dev/null 2>/dev/null; then return; fi
        sleep 1
      done
      return 1
    }
    start() { bash "$script" "$1" > "$root/$1.log" 2>&1 & children+=("$!"); }
    wait_file() {
      for ((i=0; i<120; i++)); do [[ ! -s $1 ]] || return 0; sleep 1; done
      echo "Timed out waiting for $(basename "$1")" >&2; return 1
    }
    command_id=0
    rpc() {
      command_id=$((command_id+1))
      local cmd="$root/consumer/commands/lrs-$command_id"
      printf 'method=%s\nprotocol=tri\nmessage=%s\ncount=%s\n' "$2" "${3:-}" "${4:-1}" > "$cmd.tmp"
      mv "$cmd.tmp" "$cmd.request"
      wait_file "$cmd.json"
      cp "$cmd.json" "$results/$1.json"
    }
    available() {
      local phase=$1 field=$2
      for ((attempt=0; attempt<45; attempt++)); do
        rpc "$phase" inspect
        if grep -Eq "\"lrs_server\"[[:space:]]*:[[:space:]]*\"$field\"" "$results/$phase.json"; then
          rpc "$phase-echo" echo "$phase"
          if grep -q "lrs-backend:$phase" "$results/$phase-echo.json"; then return; fi
        fi
        sleep 1
      done
      echo "$phase failed to observe CDS and a successful RPC" >&2; return 1
    }
    metrics() {
      curl -fsS --max-time 5 http://127.0.0.1:15014/metrics | awk '/^pilot_lrs_/ {print}' > "$results/$1.prom"
    }
    start_pilot false off
    start provider-agent
    start consumer-agent
    wait_file "$root/provider-bootstrap.json"
    wait_file "$root/consumer-bootstrap.json"
    start provider
    wait_file "$root/provider/provider-ready"
    start consumer
    wait_file "$root/consumer/consumer-ready"
    available off ABSENT
    metrics off
    start_pilot true on
    available on SELF
    # Let the on-phase warmup report reach the receiver before taking the baseline.
    for ((i=0; i<45; i++)); do
      metrics before
      if awk '$1=="pilot_lrs_successful_requests_total" && $2>=1 {ok=1} END{exit !ok}' "$results/before.prom"; then break; fi
      sleep 1
    done
    rpc before inspect
    rpc successes echo counted 12
    rpc errors echo probe:lrs-errors:0:10 3
    rpc after inspect
    for ((i=0; i<45; i++)); do
      metrics after
      if awk 'NR==FNR {b[$1]=$2; next} $1=="pilot_lrs_issued_requests_total" && $2-b[$1]>=21 {ok=1} END{exit !ok}' \
          "$results/before.prom" "$results/after.prom"; then break; fi
      sleep 1
    done
    for token in lrs-a lrs-b; do
      rpc "$token-start" hold-start "$token"
      wait_file "$root/provider/holds/$token.json"
      cp "$root/provider/holds/$token.json" "$results/$token-provider-active.json"
    done
    rpc dropped echo capacity
    rpc held inspect
    for ((i=0; i<45; i++)); do
      metrics held
      if awk '$1=="pilot_lrs_requests_in_progress" && $2==2 {ok=1} END{exit !ok}' "$results/held.prom"; then break; fi
      sleep 1
    done
    touch "$root/provider/holds/lrs-a.release" "$root/provider/holds/lrs-b.release"
    for token in lrs-a lrs-b; do
      for ((i=0; i<15; i++)); do
        rpc "$token-end" hold-status "$token"
        grep -q "lrs-backend:hold:$token" "$results/$token-end.json" && break
        sleep 1
      done
    done
    rpc drained inspect
    for ((i=0; i<45; i++)); do
      metrics drained
      if awk 'NR==FNR {b[$1]=$2; next} $1=="pilot_lrs_successful_requests_total" && $2-b[$1]==2 {ok=1} END{exit !ok}' \
          "$results/after.prom" "$results/drained.prom"; then break; fi
      sleep 1
    done
    rpc provider-attempts echo stats:lrs-errors
    for ((i=0; i<45; i++)); do
      metrics audit
      if awk 'NR==FNR {b[$1]=$2; next} $1=="pilot_lrs_successful_requests_total" && $2-b[$1]==1 {ok=1} END{exit !ok}' \
          "$results/drained.prom" "$results/audit.prom"; then break; fi
      sleep 1
    done
    start_pilot false rollback
    available rollback ABSENT
    metrics rollback
    ;;
  *) echo "Usage: $0 setup|istiod true/false|provider-agent|consumer-agent|provider|consumer|verify" >&2; exit 2 ;;
esac
