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

# Native Istio xDS integration (in development)

`dubbo-xds` is an optional integration for the `3.3` branch. Add it explicitly
alongside Dubbo. This guide describes configuration and supported behavior;
see the [operations guide](OPERATIONS.md) for deployment and diagnosis.

The module currently provides bootstrap loading, a process-wide shared ADS
runtime, LDS/RDS/CDS/EDS subscriptions and resource graphs, and application-level
ServiceDiscovery with MetadataService V1 and optional managed revision lookup. The client TLS
adapter reads bootstrap file providers, validates PKIX chains and xDS SANs,
and isolates connections by target, policy and certificate generation.
Provider LDS activation and transport-entry RBAC protect MetadataService
and business RPCs. Native routing applies virtual hosts,
wire paths/headers, weighted subsets and separate locality/endpoint selection.
Route/HCM deadlines, cancellation propagation, unary retry and shared
`max_requests` admission are implemented, along with fault,
RR/LEAST_REQUEST/RING_HASH and priority waiting. The declared security scope is
mTLS/SAN/ALLOW-DENY RBAC; JWT/CUSTOM is outside that support contract.
See the capability boundaries below and
[the application assembly](../dubbo-test/xds/istio/README.md#native-dubbo-application-assembly).

## Deployment contract

Use Istio's `grpc-agent` injection template. The application reads
`GRPC_XDS_BOOTSTRAP`; `pilot-agent` owns authentication to Istiod and supplies the
local ADS Unix socket and certificate files. No kubeconfig or Kubernetes API
credentials belong in the application. A Linux epoll transport is required for
ADS over UDS. Applications and registries in the same JVM share one ADS client
per agent endpoint; conflicting bootstrap identities are rejected.

The native client uses v3 state-of-the-world ADS for LDS/RDS/CDS/EDS; it does
not open Delta ADS or a v2 stream. Nonempty federation `authorities` are rejected
at bootstrap loading. A `Resource` wrapper is accepted only with a complete
embedded supported resource and a matching name. TTL, alias and heartbeat-only
wrappers are rejected rather than treated as ordinary full resources. These
boundaries belong to the current Istio grpc-agent contract; the module is not
a general implementation of every Envoy discovery transport or extension.

The client accepts and ACKs resources independently of route publication.
A replacement route waits for its dependencies. If CDS changes only the EDS
service name, the published assignment stays subscribed until the replacement
resolves. A withdrawal or an empty update on the old assignment takes effect
during the wait. A simultaneous change to security or LB policy prevents reuse.
A named rejection or absence resolves a dependency as unavailable.

The shared ADS stream requests its next response after the current callbacks
and discovery handoffs complete. Slow consumers can delay other targets on
that stream. Repeated connection errors may be coalesced per watcher while a
notification is queued. A queued resource delivery separates error batches.

## Managed applications on Kubernetes

For a namespace enrolled by Dubbo Admin, add `org.apache.dubbo:dubbo-xds` to
your existing Dubbo application at the same version as the rest of Dubbo.
For a modular Java runtime also include `dubbo-config-api` and `dubbo-rpc-dubbo`. Package the runtime dependencies
including `grpc-netty-shaded` and its Linux epoll transport. Use one Dubbo
application per Deployment. If your application does not specify a name,
the SDK uses the injected `DUBBO_XDS_MANAGED_APPLICATION` default from the
Pod template annotation `dubbo.apache.org/application` or the logical Service
name. The latter comes from the first available label among `dubbo.apache.org/service`,
`app.kubernetes.io/name` and `app`, falling back to the Deployment name. The [managed example](../dubbo-test/xds/src/main/java/org/apache/dubbo/xds/test/ManagedApplication.java)
uses ordinary exports and references. No registry, bootstrap path, discovery
target or gateway JVM properties are needed in the application.

The controller injects the local workload agent and selects Istio's
`grpc-agent` template. An injected `DUBBO_XDS_MANAGED_SOCKET` activates
the application listener. It defaults to Triple on port 50051, instance
registration and MetadataService V1 on the same port. You may set a fixed
`dubbo.protocol.port`. The managed path requires a single Triple protocol.
It leaves manually configured registries alone. For traditional applications
set the Pod template label `dubbo.apache.org/managed: "false"` before
deployment so the Pod does not depend on managed registration for readiness.

The SDK declares its exports and references over the local socket using
[Workload v2](src/main/proto/workload.proto). Only `UNIMPLEMENTED` triggers
fallback to the old v1 RPC. A complete empty snapshot removes bindings.
ADS and certificate delivery continue to use Istio's pilot-agent. Discovery
matches interface, group, version and protocol. An empty or ambiguous mapping
stays unresolved until the provider becomes available or an operator binds the
reference in Admin. An explicit `provided-by` retains manual target selection.
In the managed path startup checks default to disabled so a consumer may start
before its provider. Gate readiness on local serving state for applications
with reciprocal dependencies.

### Interface mapping and application metadata

The default managed path only needs the local `dubbo-agent`. The controller
resolves the Dubbo application separately from its Service name. For example,
a provider named `trade-orders` can use the Pod template label
`dubbo.apache.org/service: inventory` and annotation
`dubbo.apache.org/application: trade-orders`. Set both on the Deployment's
Pod template when using different names with Nacos, ZooKeeper or dual
registration. Consumers can subscribe to `tri://inventory.apps.svc.cluster.local:50051`
automatically in namespace `apps`. Use the Service port for the subscription.
EDS supplies the workload port.

A ready provider reports the revision that Dubbo calculated for its complete
application metadata. For a local binding with compatible replicas, each
EDS endpoint confirms its current revision through MetadataService V1.
Matching endpoints on the same target and transport security context can
share a verified payload. The SDK validates the application and revision
before filtering by protocol and port. Old deployments, missing hints,
gateways and separate metadata listeners retain per-endpoint V1 discovery.

Select runtime dependencies by metadata center, independently of the
instance source used by the agent. Use the same Dubbo version on both sides.

| Metadata source | Additional dependency |
| --- | --- |
| Direct MetadataService V1 | None |
| Nacos | `org.apache.dubbo:dubbo-metadata-report-nacos` and its transitive dependencies |
| ZooKeeper | `org.apache.dubbo:dubbo-metadata-report-zookeeper` and its transitive dependencies |

The SDK reuses Dubbo's existing MetadataReport and service mapping APIs.
With the default Admin installation the webhook
sets `DUBBO_XDS_MANAGED_REPORT_ADDRESS` and, when configured, the Nacos
`NAMESPACE` and Secret-backed `USERNAME` and `PASSWORD` under the same
`DUBBO_XDS_MANAGED_REPORT_` prefix. Leave both the registry and metadata
report address unset. An explicit registry disables managed discovery.
An explicit report keeps its own credentials and settings. Set
`dubbo.xds.managed.metadata-center=false` to opt out of managed reporting.

Without a matching adapter and client, automatic selection keeps direct V1
discovery. Explicitly requiring an unavailable adapter fails startup with
the required dependency name.
For manual configuration, include the matching metadata report adapter
and opt in on both sides with a single explicit report.

```properties
dubbo.xds.managed.metadata-center=true
dubbo.metadata-report.address=nacos://nacos.dubbo-system.svc:8848
```

For ZooKeeper use `zookeeper://zookeeper.dubbo-system.svc:2181` with the
appropriate ZooKeeper client. Substitute the actual service name, port and
credentials for your installation. Leave the Dubbo registry unset.
The flag enables standard interface mapping publication and application
metadata reporting by default. Providers can explicitly disable metadata
publication with `dubbo.metadata-report.report-metadata=false`.
Consumers share a watch for each referenced interface, apply deletion and
recreation events, reconcile every 15 seconds and expire stale candidates
after 30 seconds. Application
names only break ties between otherwise eligible local providers in Auto
mode. Inconsistent replica observations, multiple matches or no match
leave such ties unresolved. A pin or disabled reference takes precedence.
A failed or slow center read falls back to a direct lookup by revision
after at most one second of waiting on the center. Providers retain their
local revision during asynchronous publication and retry failed writes.
On scale-out, matching Pod and process identities keep their existing TTL.
Changed endpoints must confirm their revision again, even on a reused IP.
A payload with a mismatched application or revision is rejected.

### Application lifecycle and diagnostics

The SDK reports configuration acceptance, effective destinations and unary
call counters. The transport attachment `dubbo-xds-receipt` is reserved for
matching successful unary responses to a provider process and is consumed by
the SDK. It is not an authentication mechanism. On shutdown the managed
provider stops admitting new unary work, requests withdrawal and waits for
in-flight calls within Dubbo's shutdown budget. Allow adequate Pod termination
grace time for withdrawal and the ordinary Dubbo shutdown sequence.

## Manual discovery configuration

Configure the registry address as `xds://localhost`, registry type `service`,
and provider register mode `instance`. Remote workload registration is owned
by Kubernetes; Dubbo registration still maintains local service metadata.
Native xDS uses the ServiceDiscovery path; do not enable the separate
`mesh-enable` direct-Service mode for these references.

Each reference supplies:

| Parameter | Meaning |
| --- | --- |
| `provided-by` | Explicit Kubernetes Service or comma-separated Services |
| `provider-port` | Required Kubernetes Service port, independent of workload port |
| `protocol` | `tri` (default) or `dubbo` discovery target |
| `provider-namespace` | Namespace for a short Service name; defaults to bootstrap Node `NAMESPACE` |
| `xds.cluster-domain` | Defaults to `cluster.local` |
| `xds.metadata.application` | Provider application; defaults to the destination Service's first label |
| `xds.metadata.group` | MetadataService group; defaults to the metadata application |
| `xds.metadata.targets` | JSON object keyed by destination protocol, Service FQDN and Service port; fields override metadata defaults |
| `xds.metadata.service` | Metadata Kubernetes Service/FQDN; defaults to the business Service |
| `xds.metadata.service-port` | Metadata Service port; defaults to the business Service port |
| `xds.metadata.protocol` | Metadata `tri` or `dubbo`; defaults to the business protocol; changing it requires an explicit metadata Service port |
| `xds.metadata.timeout` | Per metadata request timeout in milliseconds, default 3000 |
| `xds.ring-size-cap` | Per Reference RING_HASH cap, default 4096, valid 1..8388608 |

The `provided-by` Reference option uses Dubbo's existing explicit application
binding. It does not fetch interface-application mapping. FQDN, Service port,
and protocol form the target identity; EDS supplies the actual workload port.
A short `service.namespace` name expands to `service.namespace.svc.cluster.local`.
Different cluster contexts at the same IP:port remain separate Directory
entries.

By default MetadataService V1 shares the business target's workload port and
protocol. A separate metadata Service/port/protocol subscribes its own resource
graph through the shared ADS runtime. It must expose the same workloads: each
business endpoint is matched to a healthy metadata endpoint at the same host.
Missing or ambiguous matches are isolated; the SDK never substitutes a different
workload's metadata. The metadata connection uses that metadata cluster's TLS,
SANs and authority, independently of the business connection. Inbound RBAC
protects the metadata port even with `filter=-default`. Istio 1.31.1 grpcgen
constructs ISTIO_MUTUAL SAN matchers from the destination ServiceAccounts;
its [CDS generator](https://github.com/istio/istio/blob/1.31.1/pilot/pkg/networking/grpcgen/cds.go#L241)
does not consume DestinationRule's custom `subjectAltNames`. The SDK enforces
the SAN matchers actually delivered by xDS. Enable V1 on the provider
(`only-use-metadata-v2=false`); for Triple, set
`metadata-service-protocol=tri` and `metadata-service-port` to the exposed Triple
workload port. Set `xds.metadata.application` when the Dubbo application differs
from the Kubernetes Service name. `xds.metadata.service-port` names the Kubernetes
Service port, and EDS resolves the actual metadata workload port; setting a
raw workload port without its corresponding xDS resource is not supported.
For example, business Service port 7070 and metadata Service port 7071 may
resolve to workload ports 17070 and 18081. Metadata V2's empty-revision request is not
used as an equivalent operation.

When metadata uses a separate target, its addresses come from that Service's
default CDS/EDS cluster. Business RDS subset selection does not narrow these
fixed per-instance metadata addresses. Outbound LDS/RDS remains available for
metadata fault and deadline handling, while TLS/SAN and admission use the
metadata target's own cluster.

Cross-Service routes resolve metadata options from the actual Istio destination
cluster (`outbound|Service-port|subset|Service-FQDN`), while business endpoints
keep the entry Reference's routing context. Use `xds.metadata.targets` in the
Reference or Registry parameters when destinations have different metadata
applications, groups, Service ports or protocols:

```json
{
  "tri://orders.shop.svc.cluster.local:7070": {
    "application": "orders-app",
    "group": "orders-metadata",
    "service-port": "7071",
    "protocol": "tri"
  },
  "tri://payments.shop.svc.cluster.local:8080": {
    "application": "payments-app",
    "service-port": "8081"
  }
}
```

Keys contain the **business** Service port and call protocol. Values describe
the metadata entry. Supported fields are `application`, `group`, `service`,
`service-port`, `protocol` and `timeout`; all values are strings. Registry and
Reference target maps merge by target and field, with Reference fields taking
precedence. Target fields override the existing `xds.metadata.*` defaults;
unspecified fields inherit those defaults, then the destination-derived values.
A short metadata `service` uses the destination's Kubernetes namespace. Unknown
fields, invalid target/port/protocol/timeout values and malformed JSON fail
Reference binding; maps are limited to 128 targets and 64 KiB per parameter.
References sharing an entry discovery target must share the complete metadata
configuration because future route updates may select any destination.

Cross-Service metadata uses the destination metadata target's fixed CDS/EDS
and its TLS/SAN/authority context. Its endpoint must uniquely match the business
workload host. The SDK isolates missing metadata and incorrect identity rather
than querying the entry Service's metadata.

Each endpoint is queried directly, outside the Registry/Directory chain.
Metadata is shared across references to the same target. The listener exposes
only interfaces actually published on the discovered protocol and workload
port. Failed initial queries isolate the endpoint and retry; refresh failure
may retain that same endpoint's valid cached metadata until expiry. Removal
immediately evicts addresses, and late responses cannot resurrect them. Metadata
endpoint/security-context changes cancel its tasks and invalidate its previous
cache. Published interface filtering always uses the business protocol/workload
port, even when metadata is fetched over another protocol or port.

Registry parameters `xds.metadata.concurrency` (default 4),
`xds.metadata.max-endpoints` (2048), `xds.metadata.ttl` (60000 milliseconds) and
`xds.metadata.refresh` (30000 milliseconds) bound metadata work and freshness.
Explicit bootstrap overrides are `xds.bootstrap.file` or
`xds.bootstrap.config`; otherwise the standard bootstrap environment variables
are used. Invalid explicit configuration does not fall through to another
source.

Without an explicit override, Registry initialization uses
`Bootstrapper.loadDefault(waitMillis)`. It caches the first successfully parsed
process default from `GRPC_XDS_BOOTSTRAP` or `GRPC_XDS_BOOTSTRAP_CONFIG`, including
the original Node. Later ApplicationModels/FrameworkModels reuse that snapshot,
even if pilot-agent rewrites the file with newly populated Pod annotations or
labels. Failed reads/parses are not cached and initialization can retry. The
snapshot remains after the last runtime lease closes, until process exit; bootstrap
configuration changes require an SDK process restart. Certificate **contents**
continue to refresh through their file provider without restarting the process.

Explicit `xds.bootstrap.file`/`xds.bootstrap.config` are loaded and validated on
each new Registry. The pool still rejects a different bootstrap fingerprint at
the same ADS endpoint; it does not ignore Node metadata or security fields to
force compatibility. `Bootstrapper.load(...)` is the fresh-source API, distinct
from the process-default accessor. This matches grpc-java 1.78's
[default bootstrap caching](https://github.com/grpc/grpc-java/blob/v1.78.0/xds/src/main/java/io/grpc/xds/GrpcBootstrapperImpl.java#L104).

## Normal SDK startup

Use normal `DubboBootstrap`, `ServiceConfig` and `ReferenceConfig` APIs with the
registry and reference parameters above. The provider's `ApplicationConfig`
must set `onlyUseMetadataV2=false`, `metadataServiceProtocol=tri` and
`metadataServicePort` to its Triple workload port. The Reference's `providedBy`
is the target Kubernetes Service, and its `provider-port` is the Service port.
When the provider application name differs, set `xds.metadata.application`.

The executable example in `dubbo-test/xds` exports the same business interface
on Triple and Dubbo, and configures the binary Reference to fetch metadata via
the Triple Service port. No custom Directory or MetadataService implementation
is needed. Normal ServiceConfig wildcard binding now selects the matching
inbound LDS resource even when its published `bind.ip` is a concrete address.
Explicit non-wildcard binding continues to use that address.

## Traffic integration

Triple references from a native xDS registry install `XdsRouter` and
`XdsCluster` in the existing Directory/Cluster pipeline. Routing shares Triple's
request metadata builder, including the actual method descriptor and Service
FQDN:Service port authority. Socket connections still use EDS workload ports.
Multiple explicit Services are selected uniformly before each Service's own
route policy is evaluated; they do not share subset identities.

xDS selects its route/cluster before StateRouter and ordinary Router filters.
The Reference option `xds.router-combination` defaults to `strict`: another router
changing the selected candidate set raises a routing conflict without retrying
into another cluster. Explicit `restrict` permits narrowing that set, but never
adding candidates or redistributing an empty subset's weight. This contract is
scoped to native xDS References; other registries retain their normal routing.

When ServiceDiscovery removes every provider, native xDS reports `UNAVAILABLE`.
This also applies to a call whose fault delay ends after withdrawal. The normal
Dubbo Directory's empty-provider forbidden signal is translated only during
native xDS address listing; upstream RBAC `PERMISSION_DENIED` remains unchanged.

Virtual-host precedence and ordered path/header/fraction matching choose the
route, then its configured weights choose the cluster independently of endpoint
count or connectivity. An unavailable selected subset fails; its weight is not
redirected to another subset. Locality selection is separate from endpoint policy
within the selected cluster. `ROUND_ROBIN` ignores endpoint weights;
`LEAST_REQUEST` uniformly samples logical endpoints with replacement and prefers the one
with fewer active attempts. Its choice_count defaults to 2, rejects values below
2 and caps larger values at 10, following
[gRFC A48](https://github.com/grpc/proposal/blob/master/A48-xds-least-request-lb-policy.md).
Locality weights remain independent. Weighted least-request, active_request_bias
and slow-start are not executed. Zero locality weights and unhealthy endpoints
are excluded before priority selection. RR and least-request ignore endpoint
weights, including zero, in discovery and selection. This changes the initial
xDS adapter's weighted RR behavior; use route or locality weights for those
explicit weighting levels, rather than relying on RR endpoint weights.
EDS rejects sparse priorities, duplicate localities within one priority and
per-priority locality weight sums above the unsigned 32-bit maximum. A missing locality weight contributes one to this sum, matching the Dubbo picker. Primary endpoints require TCP and a numeric port. Each endpoint uses its primary address for metadata and business calls. Additional addresses stay in the accepted EDS message and do not create extra invokers.
Each Reference tracks priority children and transport state independently.
Native Triple connections publish nonblocking snapshots and repeated,
independently cancellable state notifications. READY requires the HTTP/2 preface.
An initially CONNECTING priority has a 10-second grace period; explicit failure
allows immediate fallback. READY/IDLE recovery restores promotion and the next
CONNECTING grace; reconnecting after an explicit failure does not restart it.
If every remaining priority is connecting, calls keep waiting within their
original deadline. Health and zero-weight eligibility are evaluated first.
Replacing all transports in a priority starts a fresh grace period for the new
group. Removing an endpoint releases its priority listener on publication,
including when no later call reaches the picker.

CDS also accepts typed `round_robin`, `least_request`, `ring_hash` and
`wrr_locality` policy composition. Policy lists select the first supported type;
malformed supported configurations and lists with no supported type are rejected.
The locality wrapper and endpoint policy retain separate weighting semantics.

A bounded executor buffers unary and streaming calls before dispatch. Waiting
consumes the existing call budget without acquiring endpoint-active or
`max_requests` permits. Future/stream cancellation and Reference destruction
release pending work; picks consult current endpoints while retaining the chosen
route cluster. Timer threads enqueue work and never run application callbacks.
Native HTTP/2 initial connections start asynchronously; closing an unfinished
attempt releases TCP and HTTP/2 negotiation waits promptly. Point-to-point
metadata reads use the same readiness gate before admission. Native reconnect
uses bounded exponential backoff with jitter; other transports retain their
existing constructor behavior. HTTP/3 readiness is outside this integration's
HTTP/2 acceptance scope.

IPv6 primary address keys use a compressed literal and preserve explicit interface scopes. Equivalent spellings therefore collide within a ring. Deployments using expanded IPv6 literals may see key placement change on upgrade.

Legacy `RING_HASH` uses one weighted XXH64 ring across all localities in the
selected priority. Each address weight is locality weight times endpoint weight;
zero weights and unhealthy endpoints are excluded. Ring sizes must satisfy
`1 <= minimum <= maximum <= 8388608`. The reference option `xds.ring-size-cap`
defaults to 4096 and caps both sizes, following the gRPC Java baseline. Duplicate
sockets within a priority and combined weights or sums exceeding uint32 are
rejected. A certificate or Invoker replacement preserves the ring for unchanged
addresses and weights.

Route hash policies support text headers with optional RE2 rewriting and
`filter_state` key `io.grpc.channel_id`, represented by a stable identifier per
native Reference. Multiple header values use their comma-joined wire value;
`content-type` is `application/grpc`, and binary headers contribute no hash.
Supported policies combine in order, honoring terminal. Cookie, source-IP and
query-parameter hash policies follow the gRPC baseline and contribute no hash.
If none produces a hash, one random hash is chosen for the call and retained
through retries, fault/readiness waits and resource refresh. See
[gRFC A42](https://github.com/grpc/proposal/blob/master/A42-xds-ring-hash-lb-policy.md).

Connecting or idle addresses stay on the ring and buffer their selected calls;
transient failures advance to the next usable ring address. This preserves
mapping when a connection recovers. The priority aggregate follows the ring-hash
baseline, including immediate fallback after two children fail when none is
ready. `MAGLEV` is deliberately unsupported: a native Triple subscription NACKs
it and retains its last valid configuration. It never substitutes round-robin.

Each native Reference keeps its own endpoint counters, separate from shared
cluster admission. All policies record active attempts, so switching RR and
least-request or rebuilding Invokers for security/traffic updates does not erase
ongoing load on the same logical endpoint. Idle counters are removed; endpoint
removal prevents new selection while old permits release on their call's end.
Unary completion, errors and cancellation release each attempt before retry
backoff; streaming keeps its count until transport completion/cancellation,
including Reference destruction. Fault waiting and local abort perform no pick.
Point-to-point metadata calls retain their fixed instance and do not participate
in the Reference's endpoint selection counter.

Native Triple graph subscriptions validate their LB policy before accepting CDS
updates. An invalid choice_count or unsupported policy NACKs the response and
preserves the last good graph. Validators are owned by individual subscriptions;
diagnostic and binary-discovery watches can still read resources without executing
a Triple LB policy. Cached resources are validated before delivery to a new strict
subscriber.

New calls read the latest graph even when addresses and Invokers are unchanged.
Each call retains its selected route/cluster context. Native Cluster bypasses
the default Failover retry loop and applies the selected route's unary retry policy. Route
`grpc_timeout_header_max`, otherwise route `max_stream_duration`, otherwise HCM
`common_http_protocol_options.max_stream_duration` can shorten the Dubbo call
budget. An explicit zero adds no xDS limit; it does not remove Dubbo's timeout.
`RouteAction.timeout` and header offset are validated but do not implement Envoy
response timers. Remaining budget is carried in the real `grpc-timeout` header.

The local deadline covers unary and streaming calls, including a stream that has
not yet sent its first message. Expiry cancels transport immediately; terminal
observer delivery is serialized with messages and may wait for a blocked user
callback. Explicit Future cancellation propagates through deadline calls' filter
wrappers to the Triple stream. An expired call is rejected before dispatch.
When `actives` limits concurrent consumer calls, waiting for a slot consumes
the same remaining call budget. A shorter positive method wait limit still
applies. Cancelling a queued attempt wakes the waiter without releasing the
slot held by the running request.

Unary retry follows gRFC A44: route policy overrides virtual-host policy;
`cancelled`, `deadline-exceeded`, `internal`, `resource-exhausted` and `unavailable`
are supported, with at most five total attempts, exponential jittered backoff
and server `grpc-retry-pushback-ms`. Negative or invalid pushback stops retries.
Attempts and backoff consume the same total deadline. Cancellation and Cluster
destruction stop both pending retries and the active Triple stream. Each retry
uses current endpoints within the original Service/cluster; it does not select
another weighted subset. Requests retain their serialized bytes for replay,
bounded to 1 MiB per call. Larger requests make one attempt. Response headers
commit unary calls, and streaming calls are never replayed.

Explicit `StatusRpcException` failures use gRPC trailers for POJO methods as
well as IDL. Ordinary business exceptions retain Dubbo's response behavior and
are not automatically retried. Both immediate and asynchronous failures carry
response attachments, including retry pushback, to transport. The native Cluster
also owns unary transport Futures when no retry policy is present. Synchronous
dispatch obtains and registers its asynchronous transport Future before waiting.
Destroying one Reference cancels its own calls while preserving another
Reference's calls on the shared connection.

Per-try timeout, hedging, HTTP retry conditions and proxy host-selection
predicates are ignored according to the gRPC baseline. Deprecated
`max_grpc_timeout` and route `Decorator` are accepted without adding proxy
execution semantics. Fault, supported LB and priority waiting are described below.

## Protocol scope and current support

A discovery identity contains Service FQDN, Service port and call protocol.
Explicit target URIs must match the Reference's protocol. Triple subscribes
LDS/RDS/CDS/EDS; binary Dubbo subscribes its default CDS/EDS directly for TCP
Service discovery. Binary References use Dubbo's normal Directory/Cluster/LB
behavior. They do not execute xDS HTTP routing, retry, fault, ring hash or RBAC.
A binary cluster requiring xDS TLS is rejected locally; its addresses are
removed while other targets remain usable. There is no plaintext fallback.

For a Service exposing Triple at 7070 and Dubbo at 7071, configure separate
References with `protocol=tri, provider-port=7070` and
`protocol=dubbo, provider-port=7071`. These are Service ports; EDS supplies each
workload port. Metadata defaults to each protocol's own socket. To read Triple
MetadataService for binary business discovery, explicitly set
`xds.metadata.protocol=tri` and `xds.metadata.service-port=7070`. The metadata
response is still filtered by the binary business protocol and workload port.
Applications using binary business or metadata calls must include
`dubbo-rpc-dubbo` through their normal Dubbo distribution or explicit dependency;
it is a test-only dependency of this optional module.

| Capability | Documented behavior and boundary |
| --- | --- |
| Bootstrap and ADS | grpc-agent bootstrap, local UDS and shared v3 SotW LDS/RDS/CDS/EDS runtime; reconnect and last-good resources |
| Application discovery | Explicit Service FQDN + Service port + protocol; per-endpoint MetadataService V1, protocol/workload-port filtering, TTL and isolation |
| Binary Dubbo | Discovery only through the normal Dubbo Directory/Cluster/LB; a TLS-required xDS cluster is rejected without plaintext fallback |
| Triple security | Client/server mTLS, PKIX/SAN, file-provider rotation, retained-connection revalidation and inbound ALLOW/DENY RBAC for business and metadata |
| Routing | Virtual hosts, ordered wire path/header matching, weighted clusters/subsets and destination-specific metadata context |
| Deadlines and retry | One call budget, transport cancellation and bounded unary retry; no streaming replay |
| Fault | Pre-dispatch delay/abort; delay consumes the original budget and a local abort sends no upstream call |
| Admission and EDS drop | Shared max_requests and ordered per-attempt drop policy; local drops do not trigger upstream retries |
| Load reporting | SELF LRS, locality intervals, stream gauges and drop categories; requires control-plane enablement, with no endpoint/ORCA metrics |
| Load balancing | ROUND_ROBIN, LEAST_REQUEST, RING_HASH and priority/locality selection within the field semantics described above |
| MAGLEV | Explicit NACK with the last valid configuration retained; no silent replacement policy |
| Diagnostics | Resource/graph state, metadata status and cause types, load counts and certificate-provider validity; no credential or payload dumps |
| JWT/CUSTOM and outlier detection | Not part of the declared end-to-end Istio support contract in this guide |
| Per-try timeout, hedging and proxy-only retry | Ignored where accepted by the selected gRPC baseline; no proxy execution semantics |
| Revision / interface-application mapping | Managed applications use agent bindings and verified revisions with optional MetadataReport. Manual targets use direct lookup. |

SDK support requires the corresponding resources to be generated by the control
plane. A captured resource or successful ACK alone does not prove usable business
endpoints. See the [operations guide](OPERATIONS.md) for diagnosis and the
[test environment guide](../dubbo-test/xds/istio/README.md) for reproducible checks.

<a id="light-verification"></a>

## Reproducible verification
These are build/header/metadata results, not completion of the full release workflow.

From the main checkout:

```sh
mvn -pl dubbo-xds -am \
  -Dtest=BootstrapperTest,XdsClientTest,XdsServiceDiscoveryTest,XdsMetadataPortTest,XdsWireContextTest,XdsResourceLeaseTest,XdsSecurityTest,InboundSecurityTest,RbacPolicyTest,XdsRoutingTest,XdsRouteTableTest,XdsLoadBalanceTest,XdsDeadlineTest,XdsTimeoutsTest,XdsRetryTest,XdsRetryPolicyTest,XdsRetryExecutorTest,XdsCircuitBreakerTest,XdsCircuitBreakingTest,IstioResourceCaptureTest,XdsFaultPolicyTest,XdsFaultResourceValidationTest,XdsFaultExecutionTest,XdsLeastRequestTest,XdsHashPolicyTest,XdsRingHashTest,XdsRingHashRoutingTest,XdsPriorityStateTest,XdsPriorityTest,XdsDualProtocolTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

The tests include a fake ADS server plus real local Triple metadata and
business RPCs through the native Registry/Directory, address removal and
same-socket cluster isolation. Separate metadata tests cover per-workload
matching, missing/ambiguous addresses, port changes and late results, actual
metadata/business port separation, and independent metadata mTLS/RBAC/SAN
policies with a plaintext business port. Security tests exercise real local mutual TLS
handshakes, wrong SAN/root rejection, missing client identity, coherent
certificate rotation and native CertProvider loading. Real Triple RPC tests
cover MetadataService exported with `filter=-default`, business RPCs, wrong
ServiceAccount denial, plaintext rejection, online DENY/removal/restore,
last-good policy after NACK and no export with invalid initial LDS. An explicit
plaintext listener still enforces RBAC and rejects the HTTP/1 path. Routing tests
use two real providers and verify weighted/header routing, live subset changes
without Invoker recreation, an unavailable selected subset, and route/address
removal. Deadline tests use real provider calls and verify wire timeout, shorter
caller budgets, explicit-zero/HCM fallback, streaming expiry, NACK retention and
provider-visible cancellation. Retry tests cover real synchronous/asynchronous
failures, retry limits, business/permission errors, pushback, a deadline spanning
attempts, cancellation/destruction, frozen requests, live endpoint changes and
NACK retention. A transport-listener check distinguishes unary response-header
commitment from trailers-only errors. HTTP/2 regression tests cover event-loop stream lookup during deferred
flow-control callbacks and stream retirement.

Route selection acquires a cluster reference atomically with the current RDS
snapshot, following [gRFC A31](https://github.com/grpc/proposal/blob/master/A31-xds-timeout-support-and-config-selector.md).
Removing a cluster from RDS stops new calls selecting it; active calls retain its
CDS/EDS subscriptions until completion or cancellation. Unary ownership spans
all attempts and backoff; retries retain the selected cluster and consult current
CDS/EDS. CDS deletion removes its usable endpoints even while a call owns the
subscription. An old call cannot revive removed endpoints or switch to another
cluster. Streaming ownership ends on transport completion or cancellation rather
than completion of its initial invocation result. Reference destruction cancels
active streams and retry calls, and releases their ownership.

Wire-context tests use checked-in Dubbo/protobuf generated sources from
`src/test/proto/wire_echo.proto`. The fixture deliberately uses different proto
and Java packages. Metadata is produced from exported URLs using the Java
interface name and the exported wire path, as in normal configuration.
Native discovery and real synchronous/asynchronous IDL calls verify
`/xds.testing.WireEcho/SayHello`; POJO calls verify a custom exported path.
A test-only transport decorator records the provider's received HTTP/2 headers
to check authority, path, group and version. Missing group/version references
stay isolated in their own Directories. Triple now registers exact exported
wire-path mappings with group/version and removes mappings only for their owner;
the existing configured legacy fallback behavior remains available.

The fixture was generated with dubbo-maven-plugin/dubbo-compiler
3.3.7-SNAPSHOT and protoc 4.33.4, then its imports and formatting were normalized.
It is test source only and adds no generated API to the production artifact.
To regenerate from the repository root:

```sh
mvn -pl dubbo-xds org.apache.dubbo:dubbo-maven-plugin:3.3.7-SNAPSHOT:compile \
  -DdubboVersion=3.3.7-SNAPSHOT \
  -DprotoSourceDir="$PWD/dubbo-xds/src/test/proto" \
  -DoutputDir="$PWD/dubbo-xds/target/wire-fixture-generated"
```

Copy the five generated Java files under `org/apache/dubbo/xds/fixture` into
`dubbo-xds/src/test/java`, preserve the ASF license headers, and normalize imports/formatting.

The Linux agent-only control-plane probes and native business fixtures are
documented in [the test environment guide](../dubbo-test/xds/istio/README.md).

`XdsServiceDiscovery.inspectTargets()` reports discovered/available counts,
graph readiness and the latest error category without returning credentials or
metadata payloads. ADS connection state and resource metadata are available
from `XdsClient` for further diagnostics.

For Triple, the graph subscribes to the clusters of the VirtualHost selected by
the Service authority, using the same domain ranking and port handling as the
request router. A replacement route waits for its RDS, CDS and EDS results.
While it waits, the published route still observes live cluster removals, empty
endpoint sets and security changes. A named rejection without a previous value
resolves that branch as unavailable. A weighted call selecting it fails without
another draw. A rejected update to an accepted resource keeps its last valid
value. Fixed metadata discovery continues to use its own Service cluster.

In the `getXdsConfig` targets page, compare `candidateGeneration` and
`routeGeneration` within the same target. `waitingFor` identifies the first
unresolved dependency type. A published route can remain ready while its
replacement waits. These local generations are independent of ADS versions.

Bootstrap servers have ordered priority within this client. After a stream that received a response closes, Dubbo retries its server. A connection failure before the first response enables fallback when a watched resource is still missing. An accepted value or a confirmed absence satisfies that watch. The next server receives all subscriptions. Higher-priority servers continue to receive subscription changes and can regain ownership on their first watched response. A switch starts with fresh wire versions and nonces. Each cached resource keeps its effective version and CDS reporting origin until updated or removed.

The selected ADS stream reads one response at a time. Each recovering higher-priority stream can read one response to establish readiness. The client sends the ACK or
NACK after protocol validation, then waits for watcher dispatch and for discovery
to dequeue the resulting snapshots before requesting another response. A slow
watcher can therefore delay other targets on that client. Watchers must return
promptly and must never wait for a later ADS update. Metadata RPC completion is
independent of this window.

The `getXdsConfig` summary includes `adsFlowControl`. Check `pendingResponses`,
`pendingResponseBytes` and `pendingMillis` for an outstanding update. The byte
counts use serialized protobuf sizes, including each resource's Any envelope,
and do not estimate JVM heap or transport buffering. `receivedResponses`,
`maxResponseBytes`, `maxResourceBytes` and `maxProcessingMillis` cover the
shared session. `pendingDiscoveryUpdates` counts queued graph updates for the
selected discovery only.

`XdsClient.ResourceMetadata.getStatus()` distinguishes `REQUESTED`, `ACKED`,
`ABSENT`, `NACKED_WITH_LAST_GOOD` and `NACKED_WITHOUT_RESOURCE`. Version and
acceptedAt identify the last accepted resource; nonce/rejection describe the
latest response. Unsupported LB diagnostics report the policy enum, including
MAGLEV, without dumping resource payloads. An ACK describes ADS acceptance;
a Reference can still be locally unavailable because its metadata, TLS or
Directory is not ready. Consult `inspectTargets()` alongside ADS metadata.
The wire NACK applies to the response, while valid resources in that response
can still advance independently. Rejected resources retain their last valid
state according to the resource contract. Inspect each resource's accepted and
rejected versions; a response NACK does not mean every resource was rolled back.

`grpc-xds` follows the dependency BOM's `grpc.version`, matching the core,
API, transport and other gRPC artifacts at 1.81.0. The chosen gRFC behavior and
MAGLEV support boundary are implemented by Dubbo's native adapters. The module
does not invoke grpc-java's private NameResolver/LB implementation; the private
XXH64 class is used only as an independent test oracle.

## Circuit breaking and captured Istio resources

Native Triple dispatch, including per-instance MetadataService lookup, applies
the first DEFAULT `circuit_breakers.thresholds.max_requests` (default 1024).
Counters are shared across references and applications for the same workload,
cluster and EDS service name. Lowering a limit retains existing active calls;
excess calls return a local UNAVAILABLE drop without unary retry. Unary completion
releases the permit; streaming holds it until transport completion or cancellation,
including Reference destruction. Traffic-only CDS updates preserve valid metadata
cache entries while dispatch observes the current limit.

`XdsCircuitBreaker.active()` and `dropped()` describe the current active counter
lifetime. Cumulative diagnostics are separate: `XdsServiceDiscovery.inspectLoadStats()`
returns immutable shared-workload counters keyed by CDS cluster and EDS service,
including issued transport attempts, in-progress attempts, successes, errors,
circuit drops and EDS drops. Each retry is a separate attempt; metadata RPCs use
the same accounting. Streaming initial results do not finish an attempt. Actual
stream completion, non-OK status, cancellation and destruction do. Admission and
EDS drops are excluded from issued/finished counts and cannot trigger an upstream retry.
Snapshots do not reset totals. Subscribed clusters and outstanding attempts are
retained; idle retired history is bounded to 128 cluster/EDS identities and all
state is released with the shared runtime. LRS uses separate interval counters;
collecting a load report does not reset these diagnostic totals.

Native Triple evaluates EDS `policy.drop_overloads` once per attempt, in order,
before connection waiting. It supports HUNDRED, TEN_THOUSAND and MILLION denominators,
clamps unsigned numerators to 100%, and selects the first matching category.
Malformed categories/denominators NACK the EDS response and preserve last-good
resources. Point-to-point Triple metadata calls also obey their own EDS drop policy.
Binary Dubbo remains discovery-only. The sampling follows
[gRPC A27](https://github.com/grpc/proposal/blob/master/A27-xds-global-load-balancing.md);
no native Istio-generated EDS drop or LRS execution is claimed from the current captures.

## Passive endpoint ejection

When CDS supplies `outlier_detection`, the SDK executes A50 success-rate and
failure-percentage detection. State is isolated by Reference, target, cluster,
priority and logical socket. Only actual attempt outcomes count; fault aborts,
local admission/EDS drops and stream establishment or individual messages do not.
Streaming contributes one terminal outcome. Metadata discovery does not feed a
business load balancer's detector.

Ejection removes a socket from picks temporarily without deleting its discovery
metadata or closing its reusable connection. Interval, volume, minimum-host,
enforcement, maximum-ejection and recovery settings control execution. Accepted
disable/re-enable and endpoint remove/re-add create a new accounting generation;
late outcomes from old calls cannot contaminate it, even between maintenance ticks.
Label/weight-only changes retain the same logical endpoint's accounting.

The supported algorithms do not implement Envoy consecutive-failure counters or
all of its outlier extensions. Istio 1.31.1 grpcgen does not generate the required
CDS fields in the standard configuration used here. Setting DestinationRule
outlier options alone therefore does not establish SDK ejection: inspect actual
accepted CDS and use a compatible control-plane generator.

## Load reporting

Accepted CDS `lrs_server: { self: {} }` enables native LRS automatically. Other LRS
server sources NACK the CDS update and preserve the last accepted resource. An
absent `lrs_server` opens no LRS stream. Each needed bootstrap server has its own
LRS control channel and shares the ADS protocol executor; it adds no ADS stream.
The initial request preserves the bootstrap Node and advertises
`envoy.lrs.supports_send_all_clusters`. The server controls cluster filters,
`send_all_clusters` and report intervals. A zero interval pauses reporting until
a positive interval arrives. Dubbo limits positive intervals below 10 ms to
10 ms (`RATE_LIMITED`). Missing, negative, malformed or overflowing intervals
end the LRS stream and trigger independent reconnection with backoff.
LRS failure does not restart ADS or stop native business calls.

Reports distinguish the CDS origin, cluster name and EDS service name. Resource
snapshots retain their own origin even while a fallback CDS callback is pending;
an identical CDS from a different bootstrap server still updates graph watchers.
Weak resource identity references avoid retaining obsolete protobuf snapshots.
Each locality reports interval issued/success/error counts and the current
in-progress gauge. Every actual retry is an attempt; stream completion ends its
gauge. Metadata calls follow the same accounting. Local circuit drops contribute
to total drops without an EDS category, while EDS drops retain their actual category.
Endpoint-level statistics, ORCA metrics and backend utilization are not implemented.

Preparing a report does not clear its window. Backpressure postpones collection;
synchronous send failure leaves counts pending. Committing the local gRPC handoff
advances only captured checkpoints, preserving events that arrive during the send.
LRS has no report ACK, so this is best-effort delivery, not remote exactly-once
delivery. Filtered-out subscribed clusters retain their pending windows. Disabling
LRS stops accounting for new snapshots. Each shared runtime retains up to 1,024
unsent windows from retired origins, clusters or service names with no in-flight
attempts. At capacity, it evicts the oldest idle retired window and records its
unreported deltas. Active streams and current subscriptions are exempt. This
window count does not bound the number of localities or categories in a window.
The shared runtime closes streams/channels and releases all reporting state.

`XdsServiceDiscovery.inspectLoadReporting()` exposes immutable status entries keyed
by bootstrap index, such as `server-0: READY`, `PAUSED` or
`BACKOFF:UNIMPLEMENTED`. It exposes no server URI, channel credential, bootstrap
contents or exception message. The optional native application's `inspect`
includes the same map as `load_reporting`.

The protocol was checked against grpc-java 1.78's
[LoadReportClient](https://github.com/grpc/grpc-java/blob/v1.78.0/xds/src/main/java/io/grpc/xds/client/LoadReportClient.java)
and [LoadStatsManager2](https://github.com/grpc/grpc-java/blob/v1.78.0/xds/src/main/java/io/grpc/xds/client/LoadStatsManager2.java).
Dubbo owns the counters and reporting lifecycle; it does not call those private
implementations. The current Istio 1.31.1
[grpcgen CDS builder](https://github.com/istio/istio/blob/1.31.1/pilot/pkg/networking/grpcgen/cds.go)
does not set `lrs_server`, consistent with the saved captures. Local protocol and
real Triple tests do not establish Istio-generated LRS enablement.

`inspectTargets()` also reports cumulative metadata-fetch successes/failures and
an immutable per-instance `metadataFailureStatuses` map. A successful read on one
instance does not erase another instance's last failure. A successful reread clears
that instance's status; removal drops its entry. The map contains status-code names
(or EMPTY_METADATA), with no exception message, RPC payload or credential content.
`metadataFailureCauses` adds an immutable per-instance list of exception class
names, outermost first, bounded to eight causes with identity-based cycle detection.
It exposes wrapped TLS/KeyStore/connection failure types without exception messages,
stack traces or suppressed exceptions. A successful reread or endpoint removal
clears that instance's cause list; previously returned snapshots remain immutable.
An empty metadata response has a status but no exception cause list.
Fetch counts and transport-attempt counts differ when a fetch invokes multiple
MetadataService methods. Existing `lastError` remains available for compatibility.

See the [operations guide](OPERATIONS.md) for deployment checks and diagnosis of
ADS, discovery, metadata, TLS, authorization and invocation failures.

The checked-in `src/test/resources/istio-1.31.1/extension-policy/*.textproto`
fixtures preserve real grpc-agent LDS/RDS/CDS/EDS. They contain public routing,
identity and endpoint configuration, without certificate/private-key contents.
The sample contains fault delay/abort, LEAST_REQUEST and max_requests=2; the
configured outlierDetection was absent from its CDS. Baseline RDS accepts Istio
provenance metadata and the Envoy attempt-count option (ignored by gRPC xDS).
The parser accepts fault overrides and retains them for the invocation gate;
the fixture test retains the captured fault configuration. These are parser and
invocation fixtures; resource capture alone does not establish native business
execution.

## Client certificate lifecycle

The bootstrap `file_watcher` configuration supplies identity certificate,
private key and trust root paths. Files are read lazily when TLS is needed;
the configured `refresh_interval` controls subsequent refreshes. A mismatched
or incomplete update retains only the previously valid snapshot. Expired or
unavailable credentials fail TLS setup; they never select plaintext.
Missing first files or an interrupted update retry within one second, rather
than waiting for the normal refresh interval before recovery.

`XdsServiceDiscovery.inspectCertificateProviders()` and
`XdsSecurityRuntime.inspectCertificateProviders()` expose immutable snapshots by
configured provider name without initializing providers or reading files.
`NOT_LOADED` means the provider has not yet been needed; inspection does not force
TLS initialization. `READY` means accepted material is still locally usable,
including a retained valid snapshot during a failed refresh. `EXPIRED` and
`NOT_YET_VALID` describe the accepted leaf at observation time; `UNAVAILABLE`
means no currently usable material is retained. This is file-material state,
not proof of a successful handshake, peer trust or RBAC authorization.

Each snapshot contains its observation time, last accepted identity validity
timestamps, the time when changed coherent material was accepted, and only the
last refresh error's class name. Validity dates are null before an identity was
accepted or for a roots-only provider. After an accepted identity becomes
unavailable, its last accepted dates remain available for diagnosis. Unchanged
successful polling does not change the accepted-refresh timestamp. Restoring
the same accepted bytes clears a prior refresh error without a new certificate
generation or security epoch. These fields exclude paths, bootstrap settings,
certificates, SANs, private keys and key-derived fingerprints. Closed runtimes
and destroyed discoveries return an empty map.

Istiod's CA response can append its complete root bundle after an intermediate
chain, including a repeated root or an independent root during overlap. The
SDK separates that bundle from the identity chain before constructing the
KeyManager: complete DER duplicates are removed, adjacent issuer signatures are
checked, and appended configured roots or self-signed CA roots are excluded from
extra identity issuers. Unrelated workload certificates are rejected. The
TrustManager still uses only the configured root file and xDS SAN constraints;
a retired root left in an identity file never restores trust. This also avoids
the JDK PKCS12 `Certificate chain is not valid` failure.

The shared runtime notifies discovery owners after a valid rotation. Endpoint
snapshots carry an immutable certificate generation; discovery refreshes
metadata and replaces the associated Invokers. Connection keys include the
bootstrap identity, target/cluster policy and certificate version. Credentials
remain frozen for an existing connection; rotation changes new connections.
The same TLS adapter protects point-to-point metadata lookup. Binary Dubbo
rejects a cluster requiring xDS TLS because its scope is discovery only.

The parser supports the new and deprecated provider fields generated together
by Istio and rejects conflicting values. Inline secrets, SDS, custom validators
and unsupported certificate restrictions are rejected before ACK. This is a
deliberate supported-field contract, not an implementation of every Envoy TLS
option.

## Inbound security lifecycle

The provider derives its inbound listener from the bootstrap template and the
Triple bind address/port. An `xds://` application registry activates security
even when internal MetadataService is exported before RegistryProtocol.
Standalone exports may explicitly use `xds.enabled=true` with the same bootstrap
parameters. `xds.bootstrap.wait` bounds both initial LDS and certificate-file
readiness (default 30000 ms, 1..60000). Export fails before opening the socket
when either is unavailable. The inbound lease shares the consumer ADS runtime.
The Triple workload port must be represented by a Kubernetes Service target;
grpcgen does not generate inbound LDS for an unexposed metadata-only port.

The supported grpcgen layout has one filter chain, one inline HCM default
non-forwarding route, RBAC ALLOW/DENY filters and a terminal router. Unsupported
mandatory filters, TLS restrictions, listener/address mismatches and unknown
security fields are rejected before ACK. DENY wins; each ALLOW filter must
permit the request. Authenticated principals come from the verified certificate
(URI SAN, then DNS SAN, then subject), never caller-supplied identity headers.
CIDRs use actual socket addresses; there is no implicit forwarded-IP trust.

Authorization runs at the HTTP/2 transport entry before method dispatch and
message deserialization, including internal services without default filters.
Managed Triple ports admit HTTP/2 only. ALPN and the actual request `:scheme`
reflect xDS transport security. Strict TLS rejects plaintext; an explicitly
plaintext policy prevents fallback to unrelated global SSL configuration.

Each new RPC reads the current inbound policy and revalidates its TLS peer
against the current roots/SANs, including on an existing connection. Accepted
streams continue under the policy that admitted them; messages are not replayed
or individually reauthorized. LDS absence or the last exporter leaving closes
admission to new RPCs. A retired binding remains on a still-listening port until
protocol destruction closes the server, preventing a plaintext fallback window.
A malformed update retains the last accepted policy; a valid deletion does not.

## Fault execution

`XdsFaultPolicy` and `XdsFaultFilters` implement configuration validation,
independent delay/abort decisions, header percentage caps, gRPC status mapping,
ordered filter instances, most-specific overrides and a process-wide active-fault
permit. Outbound LDS validates filter instance names, mandatory types and
terminal router order.

`XdsFaultExecutor` runs after route selection and before endpoint selection,
admission and upstream retry. A local abort sends no upstream RPC and is never
retried. Delay consumes the original call budget and is applied once per logical
call; subsequent dispatch and retry keep the selected cluster while reading its
current CDS/EDS. Ordinary Dubbo business exceptions retain their response behavior.
Per-instance MetadataService applies its own wire-context policy without selecting
a different instance. Its route/HCM deadline applies even when no fault action is
active.

`XdsDeferredStream` exposes cancellation and flow control during delay, calls
`beforeStart` once, and buffers at most 128 operations per pending stream.
Encoded buffers and transport copies share byte budgets of 4 MiB per call,
16 MiB per Reference and 64 MiB per process. Allocation is admitted before
encoding; temporary wrapper argument buffers consume the same budget.
Overflow returns RESOURCE_EXHAUSTED, including when a serializer wraps the
buffer's failure; a swallowed write failure cannot publish a partial message.
Cancelled or expired waiting calls send no messages. Unary, server/client and
bidirectional streaming retain the existing transport lifecycle after dispatch.
An OK abort completes server/bidirectional streams without messages; unary and
client-streaming calls fail INTERNAL because their required response is missing.

Fault/readiness/retry execution shares at most 128 admitted calls per Reference
and 1024 per process, with four process workers and at most two active workers
per Reference. Waiting work is scheduled fairly across References.
Deadline timers release waiting resources immediately and dispatch terminal
notifications to workers, so user callbacks do not run on the deadline timer.
A terminal observer notification waits for `beforeStart` to finish; destruction
still cancels resources while that callback is blocked. The process-wide active
fault permit remains held through terminal delivery and is released exactly once.
Pending operations retain immutable encoded bytes. Reusing them across gates
does not charge the same allocation twice. A codec must support bounded streaming
encoding; deferred POJO wrappers currently require hessian2, while protobuf
requests use a pre-admitted encoding buffer. Opaque byte-array-only codecs are
rejected before whole-message allocation. These limits bound SDK-owned encoded
storage, not arbitrary application object graphs or allocations inside custom codecs.
