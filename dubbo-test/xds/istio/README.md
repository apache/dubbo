<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements. See the NOTICE file
distributed with this work for additional information
regarding copyright ownership. The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License. You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied. See the License for the
specific language governing permissions and limitations
under the License.
-->

# Istio proxyless xDS test environment

## Isolated Istiod load reporting

The optional LRS fixture runs a real Istiod and the native provider and consumer in one disposable Linux test Pod.
Each workload has its own pilot-agent, bootstrap and Unix socket. The workload reaches the agent
over its Unix socket. The agent authenticates to Istiod with a temporary
workload certificate. Istiod watches a file-backed ServiceEntry, so the Pod
can run with service-account token mounting disabled.

Build the experimental binaries from Istio tag `1.31.1` in a disposable build
directory. Apply the patches from this directory in the following order. The
file-registry change supplies an empty namespace collection when Istiod runs
without a Kubernetes registry.

```sh
for change in outlier security lrs-cds lrs-proxy lrs-server; do
  git apply "$fixture/grpcgen-1.31.1-$change.patch" || exit 1
done
git apply "$fixture/istio-1.31.1-file-registry.patch"
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -o "$out/pilot-discovery" ./pilot/cmd/pilot-discovery
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -o "$out/pilot-agent" ./pilot/cmd/pilot-agent
```

Here `fixture` is the absolute path to this directory and `out` is the output
directory. In the Pod, place `lrs-control-plane.sh` at `/tmp/lrs-test.sh`, both
binaries under `/tmp`, the matching native test application at
`/tmp/dubbo-lrs/application.jar`, and its Maven runtime JARs in
`/tmp/dubbo-lrs/lib/`. The Pod needs Bash, OpenSSL, curl and Java 21. Run the
following in the Pod. Each run uses fresh certificates and result files.

```sh
bash /tmp/lrs-test.sh setup
bash /tmp/lrs-test.sh verify
```

Copy only `/tmp/dubbo-lrs/results/` out of the Pod. Run
`python3 verify-lrs.py <copied-results-directory>` on the host. The check
compares accepted CDS and RDS, provider retry headers, Dubbo attempt counters
and Istiod metrics across the disabled, enabled and rollback phases. It holds
two real calls across a reporting interval, overflows the accepted CDS limit,
then verifies completion and gauge release. Periodic Dubbo metadata refresh
uses the same cluster capacity. The fixture schedules it outside the measured
window and checks its counters. For an independent negative control, run
`StockLrsCds <outbound-cluster-name>` with the Dubbo test runtime on a stock
Istio grpc-agent Pod. It waits for accepted EDS-type CDS and checks that the
workload opens no LRS reporter. Keep the experiment in its own Pod.
The `DUBBO_GRPC_LRS` gate is off by default.

To exercise sustained ADS backpressure locally, select
`XdsClientTest#sustainedAdsBurstSurvivesSlowAdmissionAndRepeatedReconnects`
with `-Ddubbo.xds.soakSeconds=1800`. The test records one-minute heap and flow
samples and validates every ACK, named rejection and ordered endpoint delivery.


This directory contains reproducible Istio control-plane probes and native Dubbo
RPC fixtures. Use the [module guide](../../../dubbo-xds/README.md) for SDK
configuration and the [operations guide](../../../dubbo-xds/OPERATIONS.md) for
deployment and diagnosis. Test reports belong outside the source checkout.

Unless stated otherwise, run commands from the repository root. The installation
and resource-capture commands using bare filenames run from `dubbo-test/xds/istio`.
Use an absolute `--output` path for reports; in the maintainer workspace, keep
new run reports under `~/dubbo/docs/xds/evidence/<run-id>/`.

## Installation

These fixtures target Kubernetes with virtual-kubelet workloads and Istio
`1.31.1`. Prerequisites: kubectl, Helm, Python 3, grpcurl, and the official Istio
release directory with its `manifests/charts` directory. The application image is
pinned by digest. Run the following installation commands from this directory.

```bash
bash install.sh /path/to/kubeconfig /path/to/istio-1.31.1
python3 verify-rpc.py --kubeconfig /path/to/kubeconfig --grpcurl /path/to/grpcurl --count 30
kubectl --kubeconfig /path/to/kubeconfig apply -f traffic-policy.yaml
kubectl --kubeconfig /path/to/kubeconfig apply -f strict-mtls.yaml
kubectl --kubeconfig /path/to/kubeconfig apply -f authorization-policy.yaml
```

There is one agent-only client and two agent-only providers, in `dubbo-xds-test`.
No Envoy traffic interception, gateway, or public application endpoint is used.
Port forwarding binds only to loopback and the verification script terminates it.
The providers' control port 17171 is an intentionally unsecured test utility;
security tests target business port 17070 through Service port 7070.

`traffic-policy.yaml` configures v1/v2 weights 20/80. `strict-mtls.yaml` replaces
its DestinationRule with `ISTIO_MUTUAL`, while retaining both subsets.
Applying `traffic-policy.yaml` afterwards removes that TLS policy, so always
reapply `strict-mtls.yaml` after it when maintaining the secured environment.
`authorization-policy.yaml` allows the test service account on workload port 17070.

```bash
python3 verify-rpc.py --kubeconfig /path/to/kubeconfig --count 200
python3 verify-rpc.py --kubeconfig /path/to/kubeconfig --count 1 \
  --target grpc://echo.dubbo-xds-test.svc.cluster.local:7070 \
  --expect-error 'error reading server preface'
```

For the authorization negative test, apply `deny-test-policy.yaml`, call
`verify-rpc.py --expect-error PermissionDenied`, and **delete that policy even
if verification fails**. The normal environment must not retain this DENY rule.

## Deployment contract for Dubbo

Enable injection on the namespace and use these Pod-template annotations:

```yaml
inject.istio.io/templates: grpc-agent
proxy.istio.io/config: '{"holdApplicationUntilProxyStarts": true}'
```

Istio injects an agent with `DISABLE_ENVOY=true`. It also injects
`GRPC_XDS_BOOTSTRAP=/etc/istio/proxy/grpc-bootstrap.json` into the application and
shares `/etc/istio/proxy` and `/var/lib/istio/data`. The agent owns Kubernetes
service-account authentication, its upstream connection to Istiod on port 15012,
and workload certificate issuance/rotation. Dubbo reads the bootstrap and consumes
the local ADS socket and certificates. It does not need the user's kubeconfig or
a Kubernetes API client inside the application.

The observed bootstrap contains:

| Field | Observed value / meaning |
| --- | --- |
| `xds_servers[0].server_uri` | `unix:///etc/istio/proxy/XDS` |
| `channel_creds` | `insecure` for the local Unix socket |
| `server_features` | `xds_v3` |
| `node.id`, `node.metadata` | Agent-generated workload identity; preserve them, including `GENERATOR=grpc` |
| `certificate_providers.default.plugin_name` | `file_watcher` |
| `certificate_file` | `/var/lib/istio/data/cert-chain.pem` |
| `private_key_file` | `/var/lib/istio/data/key.pem` |
| `ca_certificate_file` | `/var/lib/istio/data/root-cert.pem` |
| `refresh_interval` | `900s` |
| `server_listener_resource_name_template` | `xds.istio.io/grpc/lds/inbound/%s` |

Local `insecure` channel credentials do not select business-connection security.
That is determined separately by the xDS cluster/listener TLS contexts. The supplied
certificate provider backs those contexts. Verification checks key readability
without reading or retaining key contents. The bootstrap verifier's output
contains configuration and public workload identifiers, not credentials.

Use one SDK workload per Pod and share its ADS runtime across References and
registries. Preserve the generated Node identity. The SDK discovery and metadata
configuration contract is documented in the [module guide](../../../dubbo-xds/README.md).

## Sources

- [Istio proxyless gRPC architecture](https://istio.io/latest/blog/2021/proxyless-grpc/)
- [Istio 1.31.1 grpc-agent injection template](https://github.com/istio/istio/blob/1.31.1/manifests/charts/istio-control/istio-discovery/files/grpc-agent.yaml)
- [Istio agent bootstrap generation](https://github.com/istio/istio/blob/1.31.1/pkg/istio-agent/grpcxds/grpc_bootstrap.go)
- [Istio agent stream registration](https://github.com/istio/istio/blob/1.31.1/pkg/istio-agent/xds_proxy.go)
- [gRPC-Go bootstrap parser](https://github.com/grpc/grpc-go/blob/master/internal/xds/bootstrap/bootstrap.go)
- [gRFC A27: xDS and bootstrap](https://github.com/grpc/proposal/blob/master/A27-xds-global-load-balancing.md)
- [gRFC A29: xDS TLS security](https://github.com/grpc/proposal/blob/master/A29-xds-tls-security.md)

<a id="m5-extension-resource-capture"></a>

## Extension resource capture

`extension-policy.yaml` creates a separate `echo-policy` Service and policies,
using the existing two Go providers without replacing the baseline `echo`
policies. The fixture asks for fault, max_requests=2, LEAST_REQUEST and outlier
settings. `extension-probe.yaml` runs only `XdsResourceCapture` with its own
agent; it does not implement or prove the configured traffic behavior.

Build the module and assemble its runtime dependency jars in a local bundle,
as for the existing native probe. Do not put kubeconfig or certificate/private
key contents in the bundle. Then run:

```bash
kubectl --kubeconfig /path/to/kubeconfig apply -f extension-policy.yaml
kubectl --kubeconfig /path/to/kubeconfig apply -f extension-probe.yaml
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test wait \
  --for=condition=Ready pod/native-xds-policy-probe --timeout=180s
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test cp \
  /path/to/runtime-bundle/. native-xds-policy-probe:/probe/ -c app
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test exec \
  native-xds-policy-probe -c app -- touch /probe/ready
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test logs \
  native-xds-policy-probe -c app
```

After the capture finishes, its log must contain `XDS_CAPTURE_READY ... resources=4`
and `/probe/exit-code` must contain 0. Copy `/probe/capture` out of the application
container. It contains protobuf binaries and JSON views for LDS/RDS/CDS/EDS.
When a transitive Any descriptor is unavailable, the corresponding JSON uses
`encoding=protobuf-base64` for the entire protobuf; the `.pb` remains authoritative.
Do not mistake the diagnostic capture for resource validation or business readiness.

Always delete the temporary resources when finished, including after a failure:

```bash
kubectl --kubeconfig /path/to/kubeconfig delete \
  -f extension-probe.yaml -f extension-policy.yaml
```

Public textproto fixtures and parser checks are in
`dubbo-xds/src/test/resources/istio-1.31.1`. The extension sample contains fault,
max_requests=2 and LEAST_REQUEST; it contains no outlier_detection field.

<a id="m5-hash-resource-capture"></a>

## Hash resource capture

`hash-policy.yaml` creates independent `echo-ring` and `echo-maglev` Services,
DestinationRules and VirtualServices using the existing two providers. Both
native diagnostic collector against both Services. It checks control-plane
output only; run the native policy fixture separately to check business behavior.

Build the module and assemble its runtime jars. Replace the bundle's
`dubbo-xds-<revision>.jar` with the latest built jar before copying it and
remove stale duplicate module jars. The jar must contain `XdsResourceCapture`.
No kubeconfig or certificate/private-key contents belong in this bundle.

```bash
kubectl --kubeconfig /path/to/kubeconfig apply -f hash-policy.yaml
kubectl --kubeconfig /path/to/kubeconfig apply -f hash-probe.yaml
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test wait \
  --for=condition=Ready pod/native-xds-hash-probe --timeout=180s
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test cp \
  /path/to/runtime-bundle/. native-xds-hash-probe:/probe/ -c app
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test exec \
  native-xds-hash-probe -c app -- touch /probe/ready
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test logs \
  native-xds-hash-probe -c app
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test exec \
  native-xds-hash-probe -c app -- cat /probe/exit-code
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test cp \
  native-xds-hash-probe:/probe/ring /path/to/hash-capture/ring -c app
kubectl --kubeconfig /path/to/kubeconfig -n dubbo-xds-test cp \
  native-xds-hash-probe:/probe/maglev /path/to/hash-capture/maglev -c app
```

Require both `XDS_CAPTURE_READY ... resources=4` messages and exit-code 0.
Always clean up even after a failure:

```bash
kubectl --kubeconfig /path/to/kubeconfig delete \
  -f hash-probe.yaml -f hash-policy.yaml
```

Public textproto fixtures are in `istio-1.31.1/hash-ring` and
`istio-1.31.1/hash-maglev` under the xDS module's test resources. The SDK accepts
RING_HASH and explicitly NACKs MAGLEV while retaining the last valid graph.

<a id="m5-dual-protocol-resource-capture"></a>

## Dual-protocol resource capture

`dual-protocol-policy.yaml` creates an independent `echo-dual` Service with
Triple/grpc Service port 7070 targeting workload port 17070, and TCP/Dubbo
Service port 7071 targeting 20880. DestinationRule port settings use
ISTIO_MUTUAL for Triple and DISABLE for binary discovery. The existing Go
providers do not listen for Dubbo at 20880: this is a control-plane port-mapping
fixture, not a binary business deployment.

Build a current runtime bundle with consistent dependency versions, including
the current module jar. Apply `dual-protocol-policy.yaml` and
`dual-protocol-probe.yaml`, wait for Pod `native-xds-dual-probe`, copy the bundle
into `/probe`, then touch `/probe/ready`, as in the hash-capture steps above.
The collector's optional fourth argument selects `tri` or `dubbo`. It requires
four resources for Triple and only CDS/EDS for binary discovery.

Require both READY messages and `/probe/exit-code` 0. Copy `/probe/tri` and
`/probe/dubbo` out separately; their authoritative protobufs and JSON views
contain no certificate or private-key contents. Always clean up:

```bash
kubectl --kubeconfig /path/to/kubeconfig delete \
  -f dual-protocol-probe.yaml -f dual-protocol-policy.yaml
```

Public fixtures are in `istio-1.31.1/dual-triple` and `dual-dubbo` under the xDS
module's test resources. Use the native application below for actual
Triple/Dubbo RPCs; these capture probes check only resource and port mapping.

## Native Dubbo application assembly

The optional `xds-native-test` reactor profile builds a normal `DubboBootstrap`,
`ServiceConfig` and `ReferenceConfig` application. It does not manually construct
Directories or supply fake metadata. Run from the main repository root:

```bash
mvn -P xds-native-test -pl dubbo-test/xds -am -Dmaven.test.skip=true package
python3 dubbo-test/xds/istio/native-smoke.py \
  --kubeconfig /path/to/kubeconfig --deploy \
  --bundle "$PWD/dubbo-test/xds/target" \
  --output /path/to/native-smoke-report.json
```

The root reactor is required; a standalone `-f dubbo-test/xds/pom.xml` build
requires the parent/import BOMs and dependencies to have been installed first.
The bundle contains the executable application jar and its `lib` dependencies.
Rebuild a fresh bundle after dependency-version changes to avoid stale jars.
The native scripts resolve the executable jar from the bundle. The manifest
is a template. Let the scripts supply the exact jar name before creating Pods.

`native-application.yaml` owns the isolated namespace `dubbo-xds-native` and
three Pods: `echo-v1`, `echo-v2` and `echo-client`. Every Pod uses `grpc-agent`
injection, a pinned JRE image and an emptyDir runtime volume. The script waits
for Running, uploads the bundle and starts each provider before the consumer.
Readiness intentionally stays false until the application starts. This upload
assembly is a test fixture; it is not an immutable production application image.
Running `--deploy` again does not restart an already running JVM. Add
`--recreate` to replace only the three owned test Pods before uploading a
changed application bundle. The namespace and policies are retained.

The Service exposes Triple 7070 → workload 17070 and Dubbo 7071 → workload 20880.
Triple uses STRICT/ISTIO_MUTUAL and an ALLOW rule for service account `native-xds`.
The Dubbo port explicitly disables mTLS and provides discovery only. Both
references share the same interface/group/version but use different target
ports/protocols. MetadataService V1 is exported on Triple workload port 17070;
the binary reference explicitly reads metadata through Triple Service port 7070.
Both set the metadata application to `native-xds-provider`.

The script retains this environment for subsequent acceptance. Run without
`--deploy` to repeat calls against the retained Pods. The original Go baseline
in `dubbo-xds-test` is unaffected. To remove the owned native test environment,
including its namespace:

```bash
kubectl --kubeconfig /path/to/kubeconfig delete \
  -f dubbo-test/xds/istio/native-application.yaml
```

## Native online policy checks

For an isolated combined batch, `native-hardening.py` creates a unique namespace,
records object UIDs from create responses, and runs smoke, policy, traffic and
in-flight checks against a freshly built bundle. Set `EXPECTED_SERVER` to the
approved Kubernetes API server URL. The runner verifies an exact match with the
selected kubeconfig before contacting the cluster. Run the local regression suite
first, then build from the repository root and save reports outside the checkout:

```sh
BUILD_STARTED_AT=$(python3 -c 'import time; print(time.time())')
mvn -P xds-native-test -pl dubbo-test/xds -am -Dmaven.test.skip=true clean package
python3 dubbo-test/xds/istio/native-hardening.py \
  --expected-server "${EXPECTED_SERVER:?}" \
  --kubeconfig /path/to/kubeconfig \
  --bundle "$PWD/dubbo-test/xds/target" \
  --build-started-at "$BUILD_STARTED_AT" \
  --output /path/to/reports/native-hardening.json
```

To distribute the same bundle through a registry, use the following alternative
after the clean build above. Set `REPOSITORY` to an existing private repository
that the cluster can pull from, without a tag. Use a new tag for each build.
Keep registry credentials and the kubeconfig outside the build context.

```sh
WORK=$(mktemp -d)
python3 dubbo-test/xds/istio/native-runtime.py \
  --bundle "$PWD/dubbo-test/xds/target" --build-started-at "$BUILD_STARTED_AT" \
  --context "$WORK/context"
docker buildx build --platform linux/amd64 --push \
  --tag "${REPOSITORY:?}:${BUILD_TAG:?}" --metadata-file "$WORK/build.json" "$WORK/context"
DIGEST=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["containerimage.digest"])' "$WORK/build.json")
python3 dubbo-test/xds/istio/native-hardening.py \
  --expected-server "${EXPECTED_SERVER:?}" \
  --kubeconfig /path/to/kubeconfig --runtime-image "$REPOSITORY@$DIGEST" \
  --bundle "$PWD/dubbo-test/xds/target" --build-started-at "$BUILD_STARTED_AT" \
  --output /path/to/reports/native-image.json
```

The context contains a Dockerfile with the pinned base image and an inventory
of verified runtime files under `bundle/`. The image stores these files under
`/opt/dubbo-xds` so the emptyDir mount at `/runtime` leaves them accessible.
The runner checks the requested image in each Pod, copies the bundle inside
the container, and checks every file against the local SHA-256 inventory
before starting the JVM. Keep the local bundle unchanged through the run.
`native-smoke.py --deploy` and `native-inflight.py` also accept
`--runtime-image registry/repository@sha256:...`. Tag-only references are rejected.

For a change confined to the xDS module, add `--overlay-xds-jar` to the pinned
image command in `native-hardening.py` or `native-inflight.py`. Use the same
application and dependency jars as the image, with a newly built
`lib/dubbo-xds-<version>.jar`. The runner uploads only this jar to the Pod's
temporary runtime directory. Every runtime file must match the local inventory
before the application starts. This option does not publish an image.

For the default Kubernetes upload path, add `--upload-timeout 900` on slow links. The runtime bundle
transfer has a separate budget (600 seconds by default, bounded to 180–900).
This option also applies to the standalone smoke and in-flight scripts. Pod
startup/cleanup uses `--timeout` (180 by default, bounded to 1–300 in the combined
runner); neither setting changes RPC deadlines. Only validated runtime archive
copies use the larger transfer budget; command-file copies and other Kubernetes
operations retain their existing bounds.

On a link where a single archive transfer stalls, the combined runner accepts
`--upload-workers 2` through `--upload-workers 8`. It sends byte ranges to the
owned app container over separate `kubectl exec -i` streams. Each range and
the final assembly have Pod identity checks and share one transfer deadline.
The runner checks the reconstructed archive's SHA-256 before extraction and
the runtime inventory before startup. The default of one worker keeps
`kubectl cp`. Parallel transfers cannot be combined with `--runtime-image`.

On a high-latency link, add `--reuse-connections` to the combined runner on
a Unix host. This starts a temporary `kubectl proxy` on a private Unix socket
for metadata reads in the run's namespace. Each identity check still fetches
fresh metadata. After repeated transient proxy failures the runner repeats
the same read using a fresh kubectl process and verifies the original UID
and owner. Rejected requests and identity mismatches remain terminal.
No TCP listener, extra service account, or cluster role is
required. Regular RPC probes use one exec to publish a checksummed command
and read its result. If exec returns success with empty or truncated JSON, the
runner can read the same immutable result file up to two more times. It checks
that the responses agree on the bytes already received and never reissues the
RPC. In-flight fixtures keep a separate exec stream open on
each isolated Pod, validate request and response IDs and check the Pod UID
before and after the stream. The image must provide sh, base64 and sha256sum.
Pending requests are never resubmitted after a disconnect. Temporary results
live on the owned emptyDir until the runner deletes the Pods.

On a failed Kubernetes operation, `last_command_failure` records the operation,
a fixed failure category and an exit code when available. Use the failed stage
to distinguish upload/startup errors from RPC failures; raw command arguments,
server output and exception messages are not included in that field.

In the default mode, if the connection resets or ends while publishing a smoke RPC,
the runner checks the result for that request UUID without reissuing the RPC.
A lost acknowledgement when removing a result requires a separate check that
the file is gone. An ambiguous outcome fails the run.

This runner targets a test cluster with an existing Istiod 1.31.1 deployment.
It does not change the control plane or reuse an existing namespace. Select a
subset with `--cases smoke,policy,traffic`; the default also exercises in-flight
withdrawal and RBAC updates. Offline runner checks use
`python3 -m unittest discover -s dubbo-test/xds/istio -p test_native_hardening.py`.

The report distinguishes failed checks from cleanup results and records bundle
hashes and runtime versions. Namespace/Pod preflight and postflight checks detect
replacement but cannot make `exec`, `cp` or namespace writes atomic with respect
to another cluster writer; do not concurrently replace this run's resources.
Interrupted or unverified creation must follow the report's recovery instructions,
without adopting resources by name or copied labels.

Build and deploy the current application bundle before running:

```bash
python3 dubbo-test/xds/istio/native-policy.py \
  --kubeconfig /path/to/kubeconfig \
  --output /path/to/native-policy-report.json
```

This light verifier targets only `dubbo-xds-native`. It snapshots the current
echo VirtualService and DestinationRule into the report's `.baseline.json`
companion before making changes. It switches to 100% v1 and then 100% v2,
temporarily applies a uniquely named DENY policy and checks synchronous,
asynchronous and streaming rejection, then removes the DENY and checks recovery.
It next configures RING_HASH, confirms the actual accepted CDS policy through
the consumer's shared runtime, and checks repeated calls with four header keys.
An update to MAGLEV must report NACKED_WITH_LAST_GOOD with a controlled MAGLEV
reason, keep the accepted RING_HASH resource timestamp and retain the tested
key mappings. The application diagnostics expose only the accepted cluster
policy and ring sizes, not raw TLS/certificate resources.
The size fields are raw CDS wrapper values; omitted wrappers are omitted from
the current diagnostics. Effective bounds also depend on the Reference's cap.

The verifier restores both baseline configurations and removes its temporary
DENY in `finally`, on success or failure. A passed report requires exact spec
restoration, ACKED/READY diagnostics and a successful business call afterwards.
If the process is terminated before cleanup, remove only the uniquely named
DENY recorded by the test and restore the saved public baseline with
`kubectl apply -f /path/to/native-policy-report.baseline.json`. Do not use this
script concurrently with other edits to the owned echo policies.

This fixture checks online policy changes; it does not run a mixed-load suite.

## Native deadline, retry and fault checks

Rebuild the current bundle, upgrade the three test Pods with
`native-smoke.py --deploy --recreate --bundle /path/to/target ...`, then run:

```bash
python3 dubbo-test/xds/istio/native-traffic.py \
  --kubeconfig /path/to/kubeconfig \
  --output /path/to/native-traffic-report.json
```

The verifier installs six header-selected routes and a default v1 route in the
owned echo VirtualService. The consumer reports accepted RDS deadline/retry
knobs and fault-configuration presence, rather than treating the submitted
VirtualService as execution evidence. The business fixture recognizes
`probe:<token>:<delay-ms>:<failures>`, `stats:<token>` and `reset:<token>` messages.
All verification/statistics calls use the secured Triple business path. These
are test-app behaviors; the binary port retains its existing plain discovery
test scope. Provider counters are bounded to 256 tokens and 32 recorded attempts
per token, delays to five seconds and injected failures to ten.

The checks cover a 180ms route deadline for synchronous/asynchronous/server
streaming calls, a shorter 120ms caller budget, two unary retries with attempt
headers and a decreasing wire budget, streaming without retries, a 350ms budget
spanning attempts, 100% fault abort without provider dispatch, a 250ms fault delay
consuming the caller's budget, and deadline expiry during a 500ms fault delay
without dispatch. Provider statistics record attempts, active work, cancellation
signals, cancellation while work is still running, received wire timeout and
previous-attempt headers. A normal asynchronous completion is the control for
the timing counter, bringing the default batch to 14 business scenarios.

The script backs up the original VirtualService in a public `.baseline.json`
List, resets its recorded counters, and restores/checks the original spec, ADS
and business calls in `finally`. If interrupted, restore that saved List with
`kubectl apply -f /path/to/native-traffic-report.baseline.json`; the report lists
its test tokens for any subsequent counter cleanup. Run it without concurrent edits to echo policies.
This is a light execution batch; it does not run the mixed-load or full lifecycle
acceptance suite.
Use repeated `--case` options for a targeted rerun, such as
`--case deadline-async`. The report records the selected scope. Each business
observation is saved with `verified=false` before assertions and changes to true
only after all client/provider checks pass; failed observations are retained.
The consumer unwraps standard Future exception wrappers before reporting the
underlying RPC status, while recording exception class names without messages.

## Native concurrent request admission

Use the current application bundle, then run this verifier without concurrent
edits to the owned echo policies:

```bash
python3 dubbo-test/xds/istio/native-admission.py \
  --kubeconfig /path/to/kubeconfig \
  --output /path/to/native-admission-report.json
```

It routes calls to v1 with three retries configured and sets the Triple port's
`http2MaxRequests` to two. It waits for the actual accepted RDS/CDS values, starts
two delayed asynchronous business calls, and observes the SDK's shared active
counter. A third call must return the typed local `DropException` immediately,
increment the drop counter once and dispatch no provider request. Both admitted
calls must complete, release their permits and allow a recovery call.

The application reads the real SDK counters; it does not acquire synthetic
permits. Drop observations are sampled while the two admitted calls are active,
because the current counter is removed when active requests reach zero. They
are not cumulative workload statistics or an LRS report.

The report saves observations before assertions. Cleanup resets the recorded
provider tokens and restores both original DestinationRule and VirtualService
specs, then checks ADS and a business call. If interrupted, restore its saved
public `.baseline.json` List with `kubectl apply -f /path/to/baseline.json`.
This checks one small saturation/completion scenario; cancellation, streaming,
shared-reference load and the concentrated lifecycle suite have separate scope.

## Native security negative checks

Build the current application bundle, retain the normal native test environment,
and run:

```bash
python3 dubbo-test/xds/istio/native-security.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle /path/to/dubbo-test/xds/target \
  --output /path/to/native-security-report.json
```

The verifier creates two temporary grpc-agent Pods: one uses the allowed
`native-xds` ServiceAccount, the other uses a new ServiceAccount outside the
provider's ALLOW rule. The Java probe reads actual LDS/RDS/CDS/EDS and credentials
from its injected agent. It selects the v1 workload endpoint and directly calls
the normal Triple business interface and MetadataService V1 with consumer
filters disabled. Direct calls require a ready TLS connection first, so a
missing Directory address cannot be mistaken for an RBAC denial.

The allowed control must return a business response and nonempty metadata; the
wrong ServiceAccount must receive PERMISSION_DENIED on both interfaces. Each
probe also checks a successful TLS 1.2/h2 handshake, rejection without a client
certificate, and rejection by the native trust manager with a deliberately
incorrect expected SPIFFE SAN. This last check uses a test-only SAN predicate
against the actual server certificate; it does not change Istio's CDS or the
server certificate. The same protected workload port must close HTTP/2 and
HTTP/1 plaintext connections and a binary Dubbo heartbeat without a response.
HTTP/2 includes its initial SETTINGS frame. The binary heartbeat is encoded
with Dubbo's Hessian2 serialization and must first receive a Dubbo response
magic on the same provider's open binary fixture port 20880. This positive
control distinguishes a usable binary request from a malformed header.

Credentials stay in the injected Pods. Reports include statuses, exception class
names and a controlled SAN-mismatch flag, without key/certificate contents.
The test does not modify echo policies or restart the three business Pods. Its
`finally` cleanup deletes only resources with the matching run label, waits for
their deletion, checks all four original echo policy specs, and verifies normal
ADS/business calls. If interrupted, the report lists its temporary Pod and
ServiceAccount names and `dubbo-xds-test-run` label value for cleanup.
Do not run alongside edits to the echo policies. These are small transport and
principal negatives; JWT/CUSTOM and certificate rotation have separate scope.
Use `--identity allowed` or `--identity denied` for a targeted run. The report
records the selected scope; a single-identity pass does not replace both
identity checks. The application publishes its completed observation by renaming
a temporary report file before the verifier reads it.

## Service endpoint withdrawal and discovery isolation

Run the light verifier against the current native SDK bundle:

```sh
python3 dubbo-test/xds/istio/native-withdrawal.py \
  --kubectl kubectl \
  --kubeconfig /path/to/kubeconfig \
  --output /path/to/reports/native-withdrawal-report.json
```

It first routes Triple exclusively to v1 and requires binary discovery to retain
both providers through their independent metadata addresses. It then adds an
owned temporary Service selector label, removes v1 from that selector, and
checks accepted empty/absent EDS, Triple unavailability, binary calls to v2,
and v1 recovery. The security selector labels remain unchanged. Provider
counters verify that the new call after withdrawal never reached v1.

The verifier saves the original route/Service selector, checks resource UIDs and
label ownership before mutation, and restores the selector, provider labels,
route, discovery and business calls in `finally`. A failed run retains its
failure observation even when cleanup restores healthy diagnostics. Check both
`status` and `restored`; a restored baseline does not make a failed test pass.
This fixture checks discovery and new calls. Use the in-flight fixture below
for already dispatched calls; neither fixture is a mixed-load benchmark.

## ADS and native HTTP/2 reconnect

After updating the consumer with the current optional test-application bundle:

```sh
python3 dubbo-test/xds/istio/native-reconnect.py \
  --kubectl kubectl \
  --kubeconfig /path/to/kubeconfig \
  --output /path/to/reports/native-reconnect-report.json
```

The test application closes its actual SDK ADS transport, waits for a replacement
and checks that subscriptions stay on one shared runtime. Only this optional
test application uses reflection to reach the private ADS transport; the SDK
has no public reset hook. A fresh named v1 RDS route then proves that subsequent
control-plane updates reach the recovered client.

The next step closes actual v1 native HTTP/2 channels and observes the same
connection clients recover through native backoff. It records state transitions,
new channel identity, and TLS/h2 negotiation. The SHA-256 values come only from
public leaf certificates in the TLS session, never private-key material.
Sync, async and server-streaming calls must recover; one stream returns the
fixture's three messages. Binary calls also remain available.

The verifier compares the SDK process start time and Pod UID, and retains the
same references during both injections. It snapshots four echo policies and
checks their UIDs/specs on restoration, with ownership checks before changing
or restoring the temporary route. Failed observations are preserved separately.
This is a light SDK-to-agent ADS/native channel check. Agent-to-Istiod failure,
certificate rotation, in-flight disruption and mixed load remain separate
acceptance cases.

## Native workload certificate rotation

Build the current optional native test bundle, then run:

```sh
python3 dubbo-test/xds/istio/native-rotation.py \
  --kubectl kubectl \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target \
  --output /path/to/reports/native-rotation-report.json
```

The verifier creates a unique Service, provider/consumer Pods and narrowly
selected STRICT/ALLOW/ISTIO_MUTUAL policies in the existing native namespace.
The existing `native-xds` ServiceAccount is reused. The original echo policies
are retained and checked by UID/spec; cleanup removes only resources carrying
the run's owner label. Wait for both Running and successful bundle upload before
expecting the application readiness files.

Only these new Pods request `SECRET_TTL=6m`, `SECRET_GRACE_PERIOD_RATIO=0.5`
and zero ratio jitter from pilot-agent. Istio 1.31.1 backdates CSR certificate
NotBefore by two minutes, so the public validity span is eight minutes even
though the requested remaining lifetime at issuance is six minutes; see the
[Istio signing implementation](https://github.com/istio/istio/blob/1.31.1/security/pkg/pki/util/generate_cert.go).
See the official
[pilot-agent environment reference](https://istio.io/latest/docs/reference/commands/pilot-agent/#envvars).
A test launcher copies the actual injected bootstrap inside the Pod, changes only
file_watcher `refresh_interval` to `1s`, and sets `GRPC_XDS_BOOTSTRAP` for the
subsequent application JVM. Node, ADS endpoint and certificate paths are retained;
the original agent bootstrap is never overwritten. The tuning report records
the actual original and test intervals. Production defaults are unchanged.

The baseline and renewal observations contain only public certificate DER
SHA-256 values, validity, URI SANs, SDK security epochs and native TLS session
information. No private-key contents or digests are recorded. Passing requires
both agent leaf certificates to change with the same workload identity, both
SDK epochs to advance, and a ready native h2/mTLS session using the renewed
client and server certificates. New native channel identities, unchanged JVM
start times/Pod UIDs and zero restarts are checked. Sync, async, server-streaming
and independent binary calls are checked after renewal.

This case observes workload leaf renewal and native SDK consumption. CA/root
rotation, uninterrupted in-flight streams and mixed load have separate acceptance
requirements. A timeout or a cleaned baseline alone is not a passing result.

## Agent upstream loss and Service resource deletion

Build the current optional native bundle and run:

```sh
python3 dubbo-test/xds/istio/native-control-plane.py \
  --kubectl kubectl \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target \
  --output /path/to/reports/native-control-plane-report.json
```

`--case reconnect` or `--case deletion` selects a targeted follow-up; the default
is both and the report records its selected scope. The verifier creates a unique
Service/DR/VS selecting the existing echo providers, a consumer Pod and a public
source ConfigMap. Original provider labels, Pods and echo policies are retained.
The existing STRICT/ALLOW provider policy covers the new Service's workload
ports; the new consumer uses the allowed native-xds ServiceAccount.

The consumer Pod's extra Java relay listens only on loopback. Only its agent's
discovery address is redirected to this relay; `ISTIOD_SAN` preserves the original
Istiod server name and the CA endpoint stays direct. See the Istio 1.31.1
[agent SAN option](https://github.com/istio/istio/blob/1.31.1/pilot/cmd/pilot-agent/options/options.go)
and [upstream TLS configuration](https://github.com/istio/istio/blob/1.31.1/pkg/istio-agent/xds_proxy.go).
The relay forwards opaque TLS bytes, with no termination, credential inspection,
protocol rewriting or TLS verification bypass. The SDK reads the unchanged
agent-generated bootstrap and continues using its normal ADS UDS endpoint.

The reconnect case requires an actual active upstream connection before fault
injection. A shared flag closes it and rejects subsequent connections; public
relay counters prove closure and absence of a bypass. A new owned v2 route is
applied while disconnected: the consumer must retain its earlier v1 RDS and
continue calling v1. Removing the flag must establish a new upstream connection,
accept the fresh RDS and route sync/async/server-streaming calls to v2.

The deletion case deletes only the owned Service, waits for real CDS `ABSENT`
and zero discovered callable instances, and checks new calls stop using cached
providers. Recreating the Service with a new UID must restore discovery on the
same live references. The final checks retain one SDK runtime, JVM/Pod identities
and zero restarts. Cleanup validates run ownership/resource UIDs, removes the
new resources and rechecks original echo policy/Pod identities and business.
Failed observations and cleanup failures remain distinct from passing runs.
This is a light upstream-loss/CDS-deletion check; mixed load and all resource-type
deletion/in-flight boundaries require separate acceptance evidence.

Binary discovery retains the ordinary Dubbo Cluster and retry policy. A native
xDS binary Directory with no addresses reports a network/unavailable failure
from the listing stage. It does not classify that absence as provider
authorization denial, and provider RPC failures are outside this translation.
Ordinary service discovery and Triple's existing Cluster-level translation keep
their prior behavior. The local scope and real dual-protocol RPC regressions
cover this boundary.

### Pilot-agent container restart

Use the current native bundle with the isolated restart verifier:

```sh
python3 dubbo-test/xds/istio/native-agent-restart.py \
  --kubectl kubectl \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target \
  --output /path/to/reports/native-agent-restart-report.json
```

It creates one owned Service/DR/VS and consumer Pod selecting the retained echo
providers. The new Pod uses `restartPolicy: Always`; the original echo Pods remain
unchanged. Before signalling, the verifier checks owner label/Pod UID and confirms
that PID 1 in `istio-proxy` is `pilot-agent`. It sends SIGTERM only to that process
and requires exactly one agent restart, a new agent container ID, and unchanged
app container ID with zero app restarts. It does not close the SDK ADS channel
through a test hook or delete/recreate the consumer Pod.

Test diagnostics retain the first bootstrap used to inspect the running SDK.
The agent can rewrite its bootstrap on restart; reading that new file on every
inspect and acquiring the existing endpoint can trigger the pool's intentional
configuration-conflict guard. The verifier compares the rewritten documents only
in memory and records changed field paths, without saving their contents.
Production runtime ownership and conflict checks retain their behavior.

After Kubernetes restarts the agent, the same consumer must retain its JVM start
time, one shared runtime and resource subscription keys, resume its original v1
route, and accept a uniquely named new v2 route. Sync/async/server-stream calls
then verify v2 and binary discovery remains usable. The consumer initializes its
References once before its command loop. Result files remain until Pod cleanup;
transient exec reset/EOF is observed using the same command UUID without RPC
redispatch. Ownership/UID checks protect cleanup, followed by original echo
policy/Pod and business verification. This is a light consumer-agent restart
check; provider-agent restart, in-flight security changes, root rotation and
mixed-load acceptance retain separate scope.

Add `--new-registry` to exercise creation of a second FrameworkModel, ApplicationModel,
normal Registry and Triple/Binary References **after** the actual agent restart.
The new References wait for their own metadata discovery, execute real calls,
and then their model is destroyed. The verifier requires one shared runtime both
during and after that model and checks original sync/async/server-stream References
still work. The process default remains fixed until JVM exit, even after all leases
close; certificate-file contents continue to refresh independently. Bootstrap
configuration changes require an SDK process restart.

### In-flight requests during endpoint withdrawal

Build the optional application bundle, then run:

```sh
python3 dubbo-test/xds/istio/native-inflight.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target \
  --output /path/to/reports/native-inflight-report.json
```

The verifier creates an isolated Service, provider/consumer Pods and four
STRICT/ALLOW/routing policies using the injected grpc-agent bootstrap and normal
Dubbo APIs. Provider token files prove both requests were dispatched; one server
stream frame must reach the consumer before removing the Service selector.
After accepted empty EDS, new Triple and binary calls must fail UNAVAILABLE while
the original async unary and server stream remain active. Releasing each request
must produce the expected ordered responses and exactly one successful terminal
event. Admissions must stay at two during withdrawal and return to zero after
completion. Discovery and business recover after restoring the selector without
restarting the consumer or its Pods. Run labels and UIDs guard cleanup; retained
echo policy/Pod identities and business are checked afterward. This does not cover
client streams, bidi, CA rotation, agent restarts or mixed load.

### Actual client-streaming and bidirectional in-flight calls

Add `--all-streams` to the owned in-flight fixture:

```sh
python3 dubbo-test/xds/istio/native-inflight.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target --case withdrawal --all-streams \
  --output /path/to/reports/native-input-stream-withdrawal-report.json
```

The flag enables the separate `native_streams.proto` service in both owned Pods.
`Collect` is an IDL CLIENT_STREAM RPC; `Chat` is an IDL BI_STREAM RPC, with normal
Triple stubs, discovery and per-instance MetadataService V1. Sending one response
from a bidi method is not used as a substitute for client-streaming behavior.
Before the policy change the provider records one input message, and bidi also
returns its first response. After the change the same request writer sends a
second message and half-closes; actual provider observations must show both
messages and half-close while responses remain active. Four request admissions
must remain held until response completion. New input streams must fail exactly
once and cannot create provider dispatch files. Completion, ordered responses,
zero admissions, post-restoration calls, unchanged JVM/Pod identities and owned
cleanup are checked. `--case rbac`, `provider-agent` and `root` accept the same
flag. Each run must reach a successful terminal state and complete cleanup.

For subsequent `--all-streams` runs the verifier publishes all four release files
in one exec before observing completions sequentially. This avoids delaying the
later calls' release with observation overhead; the 180-second test RPC/provider
budget and terminal/admission conditions are unchanged. The default two-call
fixture retains its release order. RBAC/provider-agent/root combinations require
their own terminal evidence.

For SDK root rollover, run `--case root --all-streams --retired-peer` with the
current app bundle. Four A-authorized requests remain held through overlapping
A+B roots, migration of both SDK identities to B, and B-only trust. After final
trust is accepted, the same input writers send their second message and
half-close; only then are all four providers released. The default two-call
root fixture keeps its earlier overlap-then-release sequence.

Generated Java sources are checked in beside the optional app, matching the
existing xDS IDL fixture convention. Regenerate `native_streams.proto` with the
Dubbo Triple compiler and the BOM protobuf version, then format/import the stub
sources before building. The production xDS module does not depend on this service.

### In-flight requests during RBAC updates

Use the same optional bundle and isolated fixture with `--case rbac`:

```sh
python3 dubbo-test/xds/istio/native-inflight.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target --case rbac \
  --output /path/to/reports/native-inflight-rbac-report.json
```

Both held calls must be active in the provider and the first server-stream frame
must have reached the consumer before applying DENY. The temporary policy matches
only `/org.apache.dubbo.xds.test.NativeEcho/*` on workload port 17070; MetadataService
and binary discovery remain available. An actual new RPC returning PERMISSION_DENIED
is the policy-update barrier. Sync, async and server-stream calls must be denied;
a new held unary must terminate once without creating its provider dispatch file.
The previously authorized unary/server stream must remain active with two admissions,
then finish successfully when explicitly released while DENY still applies. Removing
only the owned DENY must restore new calls without restarting either Pod or the JVM.
Command results survive transient kubectl exec reset/EOF and are observed by the
same UUID until fixture cleanup. The withdrawal case remains the default. This
fixture covers initial-header authorization; it does not establish CA rotation,
JWT/CUSTOM, client-stream/bidi or mixed-load behavior.

### Provider agent restart with in-flight requests

Run the isolated in-flight fixture with `--case provider-agent`:

```sh
python3 dubbo-test/xds/istio/native-inflight.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target --case provider-agent \
  --output /path/to/reports/native-provider-agent-report.json
```

Only the owned provider Pod uses `restartPolicy=Always`; the consumer and retained
echo Pods are unchanged. After provider dispatch and the first server-stream frame,
the verifier checks ownership/UID and pilot-agent PID 1 before sending SIGTERM to
the provider's istio-proxy container. The agent must have a new container ID, one
restart and READY status while the application container retains its ID with zero
restarts. Both dispatched calls must remain active, then complete once when released,
and admissions must return to zero. Business HTTP/2 connections are kept open.
After completion, a fresh business-only DENY must reject new RPCs before dispatch,
proving that the provider's inbound LDS subscription recovers through the restarted
agent. Removing this policy must restore Triple sync/async/server-stream and binary
calls with the same consumer JVM/runtime and both Pod UIDs. These are sequential
restart/in-flight and post-restart-policy checks, each with a bounded RPC budget;
they do not establish provider JVM restart, CA rotation or mixed-load behavior.

### SDK root rollover with real Istio xDS

Build the current optional bundle and run the isolated fixture with `--case root`:

```sh
python3 dubbo-test/xds/istio/native-inflight.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target --case root \
  --output /path/to/reports/native-root-rollover-report.json
```

The test generates two independent CAs and provider/consumer identities locally.
CA signing keys stay in a private temporary directory; only workload identities
and public trust bundles are uploaded to owned Pods. The test bootstrap copy
preserves the injected Node/ADS configuration, points `file_watcher` at Pod-local
test files and uses one-second polling. Agent credentials and the cluster's
signing CA are unchanged. This exercises SDK input rotation with real Istio
LDS/RDS/CDS/EDS and STRICT/ALLOW business/metadata enforcement.

The stages are A identity/A trust, A identity/A+B trust, B identity/A+B trust,
and B identity/B trust. Held async unary/server-stream calls cross the overlap
update and must complete once with admissions released. Each phase requires
matching public leaf/root fingerprints, growing SDK security epochs for both
roles and a new ready mTLS/h2 channel using the expected local/peer identities;
the verifier does not force business reconnects. Triple calls continue after
identity migration and after A is removed, with unchanged SDK processes and Pods.
Root fingerprints are public certificate hashes; private contents and key hashes
are never reported. Local real-mTLS/Triple checks cover retired-root rejection,
including new business/metadata RPCs on an established A connection. This native
fixture does not replace that negative proof or establish rotation of Istiod's
own signing CA.

Add `--retired-peer` to the root command to exercise native rejection of a peer
that retains the original A endpoint/credentials in a separate direct-call
FrameworkModel. The peer executes business and MetadataService RPCs before
rotation and again after the normal SDK References migrate to B with A+B trust.
After both trust bundles become B-only, its new async business and metadata calls
must receive PERMISSION_DENIED with no values on the same ready TLS/h2 Channel IDs
and original A local/peer certificates. A provider claim/hold file must not exist
for the denied business token. Closing the peer must close its own transports,
while normal B References and the one shared xDS runtime continue to work.
The pin barrier explicitly awaits TLS handshake/ALPN; Invoker availability alone
does not establish an initialized TLS session. This uses test CAs with actual
Istio xDS, while the cluster's signing CA stays unchanged.

Deliberate holds and kubectl observation time are not SDK latency measurements.
Keep failed reports separate from successful reruns.

### Cross-Service metadata and workload identity

Build the optional application bundle, then run:

```sh
python3 dubbo-test/xds/istio/native-cross-service.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target \
  --output /path/to/reports/native-cross-service-report.json
```

The verifier creates 13 isolated resources: two Services with independent
business/metadata ports, two STRICT/ALLOW/DestinationRule sets, one entry
VirtualService, three normal SDK Pods and an independent destination ServiceAccount.
The source uses Service ports 7070/7072 and workload ports 17070/17071; the
destination uses 8080/8081 and 18070/18071. Their Dubbo application and metadata
groups differ, and `xds.metadata.targets` configures the destination entry.
Binary discovery remains bound to the source's 7071/20880 port and its own
metadata entry.

The scenario switches the existing Triple Reference to the destination through
Istio, checks sync/async/server streaming calls, allows only a different caller SPIFFE identity on the destination metadata
port, and verifies metadata authorization rejection, cache expiry and source/binary
isolation. The provider rejects metadata reads immediately; previously accepted
same-instance metadata may remain until its configured TTL, while business
permission is controlled independently. The verifier waits for cache expiry
before asserting address isolation. It then restores the authorized caller,
removes only the destination metadata Service port while business EDS remains,
checks that business cannot proceed with missing metadata, restores the port,
and verifies recovery on the same JVM/Pods with zero restarts and one runtime.
Run labels and recorded UIDs guard mutation/cleanup; retained echo policy specs,
UIDs, Pods, ADS and business are checked afterward. The report records final
success/failure and cleanup separately. This scenario does not cover multi-target
load, priority/member changes, CA/root rotation or other stream/agent disruptions.

The optional fixture accepts `NATIVE_XDS_PROVIDER_APP`, `NATIVE_XDS_TRIPLE_PORT`,
`NATIVE_XDS_BINARY_PORT`, `NATIVE_XDS_METADATA_PORT`,
`NATIVE_XDS_METADATA_SERVICE_PORT` and `NATIVE_XDS_METADATA_TARGETS`.
Defaults preserve the original echo deployment. These are acceptance-application
parameters; production applications configure the documented Registry/Reference
parameters directly. Public diagnostics include instance application, workload
port and actual cluster name, excluding bootstrap, credentials and metadata payloads.

### Shared workload and metadata diagnostics

The optional native application's `inspect` result includes `load_stats`, shared
across references and registries in the workload: cluster/EDS identity,
subscription state, issued/in-progress/success/error attempts, circuit drops and
EDS drops. Metadata RPCs count as transport attempts; a metadata fetch may call
more than one method. Binary business calls use ordinary Dubbo discovery and are
not accounted as native Triple dispatches. Totals survive an idle admission counter,
while retired idle history is bounded to 128 identities. This diagnostic field does
not prove that Istio/agent has enabled LRS.

`certificate_providers` observes the SDK's accepted material without reading
agent files or loading an unused provider. Each configured provider reports
`state`, `observed_at_ms`, `identity_not_before_ms`, `identity_not_after_ms`,
`last_successful_refresh_ms` and a sanitized `last_refresh_error`. READY can
describe a retained valid snapshot while refresh fails; NOT_LOADED means TLS
has not initialized the provider. Expired/not-yet-valid or unavailable material
cannot establish a new protected connection. Unavailable state retains last
accepted identity dates; roots-only and never-loaded providers have null identity
dates. Same-byte recovery clears the error without a new generation; unchanged
successful polls do not advance the accepted-material timestamp. This snapshot
is not a peer-handshake result and excludes paths, material, SANs and fingerprints.
Rebuild and deploy the app/xDS bundle before checking these fields.

`load_reporting` separately exposes native LRS status by bootstrap server index,
without bootstrap contents or credentials. Accepted CDS `lrs_server: SELF` starts
reporting; an absent field opens no stream, so an empty map is expected for the
current Istio captures. `PAUSED` means the server requested a zero interval;
`BACKOFF:UNIMPLEMENTED` means that origin has no implemented LRS service. ADS and
business RPCs continue independently. Removing the configuration stops counting
new calls, while unsent retired windows can keep their reporter alive until they
drain or the runtime closes. Cumulative `load_stats` does not reset on an LRS send.

The optional application's `accepted_endpoints` keeps `endpoint_count` and adds
`localities`: accepted region/zone/sub-zone, unsigned priority, optional locality
weight, endpoint count and health-status counts. An absent weight is reported
as null rather than invented as zero. This is a control-plane snapshot, not a
claim that a transport is ready or that failover has occurred. Use it to verify
that a priority scenario actually received multiple priority groups before
asserting provider selection.

Held-call diagnostics retain `elapsed_ms` as time at observation and additionally
record the first terminal's `completed_at_ms` and monotonic
`completion_elapsed_ms`. Repeated terminal callbacks still increment `terminals`,
so the timestamp cannot hide duplicate completion. This separates RPC completion
from slow kubectl observation without changing the 180-second call budget.

Each target also has `metadata_successes`, `metadata_failures` and
`metadata_failure_statuses` and `metadata_failure_causes`. The status map is per instance and uses sanitized
status-code names rather than exception messages. One successful instance does not
hide another instance's metadata denial. Successful rereads clear that instance's
status; endpoint removal clears its entry. Metadata TTL still governs any retained
same-instance cache, so these diagnostics do not imply immediate business revocation.
The cause map contains at most eight exception class names per failed instance,
outermost first, and stops on cycles. It never contains exception messages, stack
traces or suppressed exceptions. This helps expose TLS/KeyStore errors hidden by
an outer RuntimeException. A successful reread or removal clears the cause entry;
an empty metadata response has no exception causes.
See the SDK [operations guide](../../../dubbo-xds/OPERATIONS.md).

### Native priority transport and membership fixture

`native-priority.py` creates three providers and one consumer with owned Pod
zone/rack labels and a DestinationRule `failoverPriority`. It first requires
actual accepted EDS priorities 0/1/2.
The Triple and metadata port policies explicitly carry locality and outlier
settings, because a TLS-only port policy does not inherit destination-level LB
fields. The outlier setting enables Istio's EDS priority generation here; this
fixture does not assert SDK outlier ejection execution.
An explicit test-only
`NATIVE_XDS_LISTENER_CONTROL=true` file command closes a provider's business
Triple listener through public Dubbo transport APIs, while a separate metadata
listener and binary listener remain. After the 10-second metadata TTL, successful
rereads and all three available instances must still be observed before RPC
selection is asserted. This distinguishes transport failover from EDS withdrawal.
The check waits for metadata freshness before sampling business selection, so
the RPC's elapsed time is not a measurement of failover detection latency.
Concentrated timing/load acceptance remains separate.

```sh
python3 dubbo-test/xds/istio/native-priority.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target \
  --output /path/to/native-priority-report.json
```

The fixture closes priority zero and then priority one, restores only those
provider application containers with one guarded restart each, and withdraws/
returns priority zero through its owned Service membership label. The consumer
JVM/References/shared ADS runtime and every agent/Pod must remain. Binary checks
prove discovery and calls only, without claiming Triple's priority semantics.
All resources are guarded by owner and recorded UID; cleanup also checks the
retained echo policies, Pod UIDs and business baseline.

### Real Istiod signing-CA environment

`native-istiod-ca.py` provides an owned control-plane/agent gate before the
normal Dubbo RPC rollover gate. It renders the official Istio chart into a
unique revision, with separate control/workload namespaces, a private plugged
intermediate signing key, a unique trust ConfigMap and discovery selectors.
`ISTIO_MULTIROOT_MESH=true` permits the A → A+B → B root transitions. Workload
certificates are issued by Istiod through the injected pilot-agent; the script
checks the expected intermediate signature, exact SPIFFE URI and rejection
under the other root, plus actual root files/ConfigMap distribution.

Requires Helm, OpenSSL and Python PyYAML:

```sh
python3 dubbo-test/xds/istio/native-istiod-ca.py \
  --kubeconfig /path/to/kubeconfig \
  --istio-dir /path/to/istio-1.31.1 \
  --output /path/to/real-istiod-ca-report.json
```

Keys stay in a private temporary directory and the owned Kubernetes Secret;
reports contain public certificate fingerprints and resource identities.
The run must keep the Istiod/probe containers and Pod UIDs, clean owned
cluster/namespace resources, and preserve the original Istiod, roots and echo
baseline. Passing this environment gate alone does not prove Dubbo RPC
continuity across an Istiod signing-CA rollover.

To include normal Dubbo SDK provider/consumer verification, add
`--bundle dubbo-test/xds/target`. `native-istiod-ca-sdk.py` creates an owned
ServiceAccount, three-port Service, STRICT/ALLOW policies, per-port TLS
DestinationRule and two SDK Pods in the isolated workload namespace. The SDKs
use Pod-local copies of the injected bootstrap with the original Node, ADS
and credential paths; only file polling is shortened to one second. Agent
credentials are still signed by the actual owned Istiod CA.

Each phase requires both public workload chains to validate under that phase's
intermediate and roots, exact workload SPIFFE identities, matching SDK public
certificate observations, advancing security epochs, and new TLSv1.2/1.3 h2
business sessions consuming both current leaf certificates. Normal application
discovery must retain one shared runtime and both protocol targets. The separate
STRICT metadata listener must receive successful rereads beyond the ten-second
test metadata TTL. The temporary point-to-point metadata Invoker is destroyed
after each read, so this verifies the fresh authenticated metadata path without
claiming a retained metadata channel snapshot. Sync/async/server-stream Triple
and binary discovery business samples run at every phase. SDK JVMs, Pods and
all container identities must remain.

### Actual destination SAN mismatch and recovery

`native-destination-san.py` preserves the actual Istio CDS destination SAN rules
while changing an owned provider's test-app identity files to a different
ServiceAccount's certificate and key, issued by the real mesh Istiod through
that account's injected pilot-agent. The provider Pod's ServiceAccount and
Service selector remain, as do the original Node/ADS and agent credential files.
The test keeps Triple business and metadata on separate Service ports 7070/7072
and workload ports 17070/17072; binary 7071/20880 proves discovery only.

```sh
python3 dubbo-test/xds/istio/native-destination-san.py \
  --kubeconfig /path/to/kubeconfig \
  --bundle dubbo-test/xds/target \
  --output /path/to/native-destination-san-report.json
```

The test application's `inspect` reports public accepted CDS TLS/SAN matchers.
Its `tls-peer` command uses the existing shared runtime and actual default
CDS/EDS for a fresh handshake at each port. A separate PKIX-only test handshake
keeps the same roots while removing SAN constraints solely for that handshake:
the wrong server leaf must succeed there and fail with `san_mismatch=true`
under the actual xDS policy. Normal References and metadata fetches always keep
the original SAN checks. A handshake result includes public peer fingerprints,
so the control must actually see the different ServiceAccount certificate.
Actual CDS payload hashes must remain identical throughout all three phases.

Private keys stay in memory, mode-600 temporary verification files and the owned
app's test identity files; they must never be written to reports or logs.
This is a single-Service two-port destination check.

Add `--cross-service` to the destination-SAN command to make Entry A's Triple
RDS select B while its binary Reference still discovers A. A/B use different
ServiceAccounts and metadata applications/groups; `xds.metadata.targets`
overrides B's metadata entry. Both use the same Service port numbers, so the
test also requires the destination FQDN to keep their contexts distinct.
The former donor becomes the ordinary A provider. B's test-app identity is
temporarily replaced with A's real agent credential, then restored from B's
current agent files; actual CDS, selectors, SAs and normal SAN rules stay.

### Four admitted RPC forms across actual Istiod CA transitions

Add `--inflight` to `native-istiod-ca.py --bundle ...` to keep one async unary,
server stream, actual IDL client stream and bidi call admitted under A through
root overlap, B identity migration and retirement of A. The owned provider and
consumer enable the stream fixture and explicitly set
`NATIVE_XDS_HOLD_BUDGET_MS=1200000` (20 minutes) before starting Java. This
bounded test budget accommodates real agent renewal and Kubernetes projection
latency. Other fixtures retain the 180-second default; production timeouts and
grace remain unchanged. Each call records its budget once at creation, and CA
phases never extend it.

The verifier requires four active admissions, one provider dispatch per token,
zero client terminals and unchanged initial input/half-close state at every
phase. New-call TLS evidence selects fresh channels rather than counting the
old A channel retained by admitted streams. Under B-only trust, the original
input writers send the second message and half-close; admissions remain held
until all provider releases are published together. Completion must contain
the exact ordered responses and one terminal, provider RELEASED without
cancellation or redispatch, and elapsed time inside the original test budget.
Admissions must return to zero. The same SDK processes/References/runtime,
agents/Pod UIDs, control plane and retained baseline are still checked.
