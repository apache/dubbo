# TCP TLS certificates and connection timeouts

Set `dubbo.ssl.refresh-interval-ms` to a positive interval, for example
`10000`, to reload file-backed TCP TLS certificates and keys. The setting is
application-scoped and defaults to zero. It applies to the built-in
`SslConfig` certificate provider. Custom providers continue to resolve their
own certificates.

Dubbo loads the first context when it starts a listener or initializes a
client. It checks the configured files on a background thread and builds a
new context when the key, certificate, trust material, password or client
authentication policy changes. A failed refresh keeps the last identity while
its certificate remains valid. Newly accepted or opened connections use the
latest valid context. Established connections keep their existing TLS session.

For the two Netty TCP clients, `connect.timeout` limits TCP setup and the
subsequent TLS handshake together. The port-unification client also uses the
remaining connection budget for the HTTP/2 connection preface when applicable.
If TCP succeeds and TLS does not complete within the remaining budget, the
client closes that attempt and reports the TLS failure.

`ssl.handshake.timeout` is a separate URL parameter in milliseconds. It
defaults to 10,000 and limits the handshake itself. Increasing it leaves the
outer connection budget at the value configured by `connect.timeout`.
