# Troubleshooting TCP TLS in Dubbo Java

Use this guide to diagnose TLS connections for the Dubbo protocol and for Triple over HTTP/2. See the [TLS setup guide](https://dubbo.apache.org/en/overview/mannual/java-sdk/tasks/security/tls/) for configuration examples and the [configuration reference](https://dubbo.apache.org/en/overview/mannual/java-sdk/reference-manual/config/properties/#dubbossl) for property names.

## Verify the certificate and the intended endpoint

For a provider using the built-in certificate provider, check that the application can read the file paths in `dubbo.ssl.server-key-cert-chain-path` and `dubbo.ssl.server-private-key-path`. The public key in the leaf certificate must match the private key. If the private key is encrypted, configure `dubbo.ssl.server-key-password` through the application's configuration system.

Check the name or IP used by the consumer against the certificate's subject alternative names. Check the validity dates and the chain used by the consumer. For mutual TLS, verify both sides' trust collections and verify that the consumer provides its own certificate and key.

From the consumer's network, check the TLS endpoint directly. Use the DNS name expected by the certificate and the same trust bundle as the consumer.

```sh
openssl s_client -connect provider.example:50051 \
  -servername provider.example -verify_hostname provider.example \
  -CAfile ca.pem -verify_return_error -alpn h2 </dev/null
```

The `-alpn h2` check applies to Triple over HTTP/2. Use the provider's actual port and remove the ALPN argument when checking the native Dubbo protocol. For a mutual TLS endpoint, use a test identity permitted by the server and add `-cert client.pem -key client.key`.

## Determine where the connection fails

1. If the TCP connection fails, check the address, port, service listener and network route.
2. If TCP connects and TLS negotiation fails, check the local exception on both the consumer and the provider. Certificate validation, certificate loading and protocol negotiation can fail on different sides of the connection.
3. If the handshake succeeds, check the negotiated ALPN for Triple over HTTP/2, then inspect the RPC deadline and application response separately.

Netty selects OpenSSL when its native provider is available and uses the JDK provider otherwise. At DEBUG level, the TCP TLS context builder logs the selected provider under `org.apache.dubbo.remoting.transport.netty4.ssl.SslContexts`. When checking native loading, Netty also exposes the reason through `io.netty.handler.ssl.OpenSsl.unavailabilityCause()`.

When sharing a diagnostic result, include the Dubbo and JDK versions, transport, failing phase, exception type, and provider selection. Use certificate metadata such as dates and subject alternative names where relevant.
