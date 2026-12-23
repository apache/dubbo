/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.dubbo.remoting.transport.netty4.ssl;

import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.resource.Disposable;
import org.apache.dubbo.common.ssl.Cert;
import org.apache.dubbo.common.ssl.ProviderCert;
import org.apache.dubbo.common.utils.NamedThreadFactory;

import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import io.netty.handler.ssl.SslContext;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.CONFIG_SSL_PATH_LOAD_FAILED;

/** Proactively reloads the application-wide, file-backed TLS identities off the Netty I/O threads. */
public final class RefreshingTcpSslContexts implements Disposable {
    private static final ErrorTypeAwareLogger LOGGER =
            LoggerFactory.getErrorTypeAwareLogger(RefreshingTcpSslContexts.class);
    private final ScheduledThreadPoolExecutor executor =
            new ScheduledThreadPoolExecutor(1, new NamedThreadFactory("dubbo-tls-refresh", true));
    private volatile Role<PreparedServerCert> server;
    private volatile Role<SslContext> client;

    boolean hasServer() {
        return server != null;
    }

    PreparedServerCert server(Supplier<ProviderCert> material, int interval) {
        Role<PreparedServerCert> current = server;
        return current != null ? current.get() : prepareServer(material, interval);
    }

    private synchronized PreparedServerCert prepareServer(Supplier<ProviderCert> material, int interval) {
        if (server == null) {
            server = prepare(material, SslContexts::buildServerSslContext, PreparedServerCert::new, interval);
        }
        return server.get();
    }

    Supplier<SslContext> client(Supplier<Cert> material, int interval) {
        Role<SslContext> current = client;
        return current != null ? current::get : prepareClient(material, interval);
    }

    private synchronized Supplier<SslContext> prepareClient(Supplier<Cert> material, int interval) {
        if (client == null) {
            client = prepare(material, SslContexts::buildClientSslContext, (cert, context) -> context, interval);
        }
        return client::get;
    }

    private <T extends Cert, R> Role<R> prepare(
            Supplier<T> material, Function<T, SslContext> build, MaterialView<T, R> view, int interval) {
        Role<R> role = new Role<>();
        Runnable update = () -> {
            T cert = material.get();
            if (cert == null) {
                throw new IllegalStateException("TLS material is unavailable");
            }
            byte[] fingerprint = TcpSslContextCache.fingerprint(cert);
            Generation<R> previous = role.current;
            if (previous != null && TcpSslContextCache.isCurrent(previous.validity, fingerprint)) {
                return;
            }
            PemIdentity.verify(cert);
            SslContext context = build.apply(cert);
            TcpSslContextCache.Entry validity =
                    TcpSslContextCache.createEntry(context, fingerprint, cert.getKeyCertChain(), null);
            if (validity == null || !validity.isValid()) {
                throw new IllegalStateException("TLS certificate material is outside its validity window");
            }
            role.current = new Generation<>(view.create(cert, context), validity);
        };
        update.run();
        executor.scheduleWithFixedDelay(
                new Runnable() {
                    private boolean failed;

                    @Override
                    public void run() {
                        try {
                            update.run();
                            if (failed) {
                                LOGGER.info("TLS certificate refresh recovered");
                                failed = false;
                            }
                        } catch (RuntimeException error) {
                            if (!failed) {
                                LOGGER.warn(
                                        CONFIG_SSL_PATH_LOAD_FAILED,
                                        "",
                                        "",
                                        "TLS certificate refresh failed: "
                                                + error.getClass().getSimpleName());
                                failed = true;
                            }
                        }
                    }
                },
                interval,
                interval,
                TimeUnit.MILLISECONDS);
        return role;
    }

    @Override
    public synchronized void destroy() {
        executor.shutdownNow();
        if (server != null) {
            server.current = null;
        }
        if (client != null) {
            client.current = null;
        }
    }

    private interface MaterialView<T, R> {
        R create(T cert, SslContext context);
    }

    private abstract static class PemIdentity extends SslContext {
        static void verify(Cert cert) {
            try (InputStream chain = cert.getKeyCertChainInputStream();
                    InputStream key = cert.getPrivateKeyInputStream()) {
                if (chain == null || key == null) {
                    throw new IllegalArgumentException("TLS identity requires both certificate and private key");
                }
                X509Certificate publicCert = toX509Certificates(chain)[0];
                PrivateKey privateKey = toPrivateKey(key, cert.getPassword());
                String signatureAlgorithm;
                switch (privateKey.getAlgorithm()) {
                    case "RSA":
                        signatureAlgorithm = "SHA256withRSA";
                        break;
                    case "EC":
                        signatureAlgorithm = "SHA256withECDSA";
                        break;
                    default:
                        return;
                }
                Signature signature = Signature.getInstance(signatureAlgorithm);
                signature.initSign(privateKey);
                signature.update((byte) 0);
                byte[] proof = signature.sign();
                signature.initVerify(publicCert);
                signature.update((byte) 0);
                if (!signature.verify(proof)) {
                    throw new IllegalArgumentException("TLS certificate and private key do not match");
                }
            } catch (GeneralSecurityException | IOException error) {
                throw new IllegalArgumentException("Could not verify TLS certificate identity", error);
            }
        }
    }

    private final class Role<R> {
        private volatile Generation<R> current;

        R get() {
            Generation<R> last = current;
            if (executor.isShutdown() || last == null || !last.validity.isValid()) {
                throw new IllegalStateException("No valid TLS certificate material is available");
            }
            return last.value;
        }
    }

    private static final class Generation<T> {
        private final T value;
        private final TcpSslContextCache.Entry validity;

        private Generation(T value, TcpSslContextCache.Entry validity) {
            this.value = value;
            this.validity = validity;
        }
    }

    static final class PreparedServerCert extends ProviderCert {
        final SslContext context;

        private PreparedServerCert(ProviderCert cert, SslContext context) {
            super(null, null, null, null, cert.getAuthPolicy());
            this.context = context;
        }
    }

    static final class PreparedClientCert extends Cert {
        final Supplier<SslContext> context;

        PreparedClientCert(Supplier<SslContext> context) {
            super(null, null, null);
            this.context = context;
        }
    }
}
