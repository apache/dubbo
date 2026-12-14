# Apache Dubbo Java 3.3.8

## What changed

- Use the optional `dubbo-xds` module to discover Triple workloads through Istio. The managed mode works with Dubbo Admin 0.8.0 and Workload v2 to resolve revision-specific metadata. Discovery also handles endpoint changes, recovery and load reporting. ([#16618](https://github.com/apache/dubbo/pull/16618), [#16700](https://github.com/apache/dubbo/pull/16700), [#16715](https://github.com/apache/dubbo/pull/16715))
- Choose a Triple codec by Content-Type and advertise supported formats to consumers. Configure a maximum server connection age to rotate long-lived connections. ([#16702](https://github.com/apache/dubbo/pull/16702), [#16454](https://github.com/apache/dubbo/pull/16454))
- Investigate slow calls with client timer and callback timings, RPC traces, Nacos push diagnostics and timeout archives. Change a named logger temporarily through QoS. ([#16635](https://github.com/apache/dubbo/pull/16635), [#16639](https://github.com/apache/dubbo/pull/16639), [#16622](https://github.com/apache/dubbo/pull/16622))
- Refresh TCP TLS identities and bound server handshake work. Connection failures include more handshake context. ([#16627](https://github.com/apache/dubbo/pull/16627), [#16634](https://github.com/apache/dubbo/pull/16634), [#16640](https://github.com/apache/dubbo/pull/16640))
- Fix error handling for closed and unallocated Triple streams, release buffers and HTTP decoders, and report a timeout in forking clusters. ([#16629](https://github.com/apache/dubbo/pull/16629), [#16666](https://github.com/apache/dubbo/pull/16666), [#16684](https://github.com/apache/dubbo/pull/16684), [#16686](https://github.com/apache/dubbo/pull/16686), [#16696](https://github.com/apache/dubbo/pull/16696), [#16712](https://github.com/apache/dubbo/pull/16712))

## Upgrade from 3.3.7

Set `org.apache.dubbo:dubbo-bom` to `3.3.8` and align any explicitly versioned Dubbo modules. Add `org.apache.dubbo:dubbo-xds` only for applications using native xDS. For a rolling upgrade, keep the existing Triple format until providers advertise the format you want to enable. Test the new format on one method before changing service defaults.

[Native xDS example](https://github.com/apache/dubbo/tree/3.3.8/dubbo-test/xds/istio) · [Dependency versions](https://github.com/apache/dubbo/blob/3.3.8/dubbo-dependencies-bom/pom.xml)

[Full changelog](https://github.com/apache/dubbo/compare/3.3.7...3.3.8)
