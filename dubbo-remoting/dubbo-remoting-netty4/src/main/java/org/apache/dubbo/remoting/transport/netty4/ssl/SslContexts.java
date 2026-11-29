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

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.logger.ErrorTypeAwareLogger;
import org.apache.dubbo.common.logger.LoggerFactory;
import org.apache.dubbo.common.ssl.AuthPolicy;
import org.apache.dubbo.common.ssl.Cert;
import org.apache.dubbo.common.ssl.CertManager;
import org.apache.dubbo.common.ssl.ProviderCert;
import org.apache.dubbo.common.ssl.impl.SSLConfigCertProvider;
import org.apache.dubbo.remoting.transport.netty4.ssl.RefreshingTcpSslContexts.PreparedClientCert;
import org.apache.dubbo.remoting.transport.netty4.ssl.RefreshingTcpSslContexts.PreparedServerCert;
import org.apache.dubbo.rpc.model.ApplicationModel;

import javax.net.ssl.SSLException;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketAddress;
import java.security.Provider;
import java.security.Security;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;

import static org.apache.dubbo.common.constants.LoggerCodeConstants.TRANSPORT_FAILED_CLOSE_STREAM;

public class SslContexts {

    private static final ErrorTypeAwareLogger logger = LoggerFactory.getErrorTypeAwareLogger(SslContexts.class);

    public static SslContext buildServerSslContext(URL url, ProviderCert providerCert) {
        if (providerCert instanceof PreparedServerCert) {
            return ((PreparedServerCert) providerCert).context;
        }
        if (providerCert.getClass() != ProviderCert.class) {
            return buildServerSslContext(providerCert);
        }
        return getContextCache(url).getServer(providerCert);
    }

    public static ProviderCert getServerCertificate(URL url, SocketAddress peer) {
        CertManager manager = certManager(url);
        int interval = refreshInterval(url);
        if (interval <= 0) {
            return manager.getProviderConnectionConfig(url, peer);
        }
        RefreshingTcpSslContexts existing =
                url.getOrDefaultApplicationModel().getBeanFactory().getBean(RefreshingTcpSslContexts.class);
        if ((existing == null || !existing.hasServer()) && !hasServerIdentity(url)) {
            return manager.getProviderConnectionConfig(url, peer);
        }
        return manager.getProviderConnectionConfig(
                url,
                peer,
                provider -> provider.getClass() == SSLConfigCertProvider.class
                        ? refreshingContexts(url).server(() -> provider.getProviderConnectionConfig(url), interval)
                        : provider.getProviderConnectionConfig(url, peer));
    }

    public static void prepareServerRefresh(URL url) {
        int interval = refreshInterval(url);
        if (interval > 0 && hasServerIdentity(url)) {
            SSLConfigCertProvider provider = new SSLConfigCertProvider();
            refreshingContexts(url).server(() -> provider.getProviderConnectionConfig(url), interval);
        }
    }

    public static SslHandler newServerSslHandler(URL url, SslContext context, ByteBufAllocator allocator) {
        ApplicationModel application = url.getOrDefaultApplicationModel();
        Executor executor = application
                .getBeanFactory()
                .getOrRegisterBean(ServerTlsHandshakeExecutor.class)
                .executor();
        SslHandler handler = executor == null ? context.newHandler(allocator) : context.newHandler(allocator, executor);
        handler.setHandshakeTimeoutMillis(handshakeTimeout(url));
        return handler;
    }

    public static SslContext buildServerSslContext(ProviderCert providerConnectionConfig) {
        SslContextBuilder sslClientContextBuilder;
        InputStream serverKeyCertChainPathStream = null;
        InputStream serverPrivateKeyPathStream = null;
        InputStream serverTrustCertStream = null;
        try {
            serverKeyCertChainPathStream = providerConnectionConfig.getKeyCertChainInputStream();
            serverPrivateKeyPathStream = providerConnectionConfig.getPrivateKeyInputStream();
            serverTrustCertStream = providerConnectionConfig.getTrustCertInputStream();
            String password = providerConnectionConfig.getPassword();
            if (password != null) {
                sslClientContextBuilder =
                        SslContextBuilder.forServer(serverKeyCertChainPathStream, serverPrivateKeyPathStream, password);
            } else {
                sslClientContextBuilder =
                        SslContextBuilder.forServer(serverKeyCertChainPathStream, serverPrivateKeyPathStream);
            }

            if (serverTrustCertStream != null) {
                sslClientContextBuilder.trustManager(serverTrustCertStream);
                if (providerConnectionConfig.getAuthPolicy() == AuthPolicy.CLIENT_AUTH) {
                    sslClientContextBuilder.clientAuth(ClientAuth.REQUIRE);
                } else {
                    sslClientContextBuilder.clientAuth(ClientAuth.OPTIONAL);
                }
            }
            if (providerConnectionConfig.getTrustManagerFactory() != null) {
                sslClientContextBuilder.trustManager(providerConnectionConfig.getTrustManagerFactory());
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not find certificate file or the certificate is invalid.", e);
        } finally {
            safeCloseStream(serverTrustCertStream);
            safeCloseStream(serverKeyCertChainPathStream);
            safeCloseStream(serverPrivateKeyPathStream);
        }
        try {
            String[] protocols = providerConnectionConfig.getApplicationProtocols();
            if (protocols.length == 0) {
                protocols = new String[] {ApplicationProtocolNames.HTTP_2, ApplicationProtocolNames.HTTP_1_1};
            }
            return sslClientContextBuilder
                    .sslProvider(findSslProvider())
                    .ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
                    .applicationProtocolConfig(new ApplicationProtocolConfig(
                            ApplicationProtocolConfig.Protocol.ALPN,
                            ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                            ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                            protocols))
                    .build();
        } catch (SSLException e) {
            throw new IllegalStateException("Build SslSession failed.", e);
        }
    }

    public static SslContext buildClientSslContext(URL url) {
        return clientSslContexts(url).get();
    }

    public static Supplier<SslContext> clientSslContexts(URL url) {
        int interval = refreshInterval(url);
        CertManager manager = certManager(url);
        Cert consumerConnectionConfig = interval <= 0 || !hasClientIdentity(url)
                ? manager.getConsumerConnectionConfig(url)
                : manager.getConsumerConnectionConfig(
                        url,
                        provider -> provider.getClass() == SSLConfigCertProvider.class
                                ? new PreparedClientCert(refreshingContexts(url)
                                        .client(() -> provider.getConsumerConnectionConfig(url), interval))
                                : provider.getConsumerConnectionConfig(url));
        if (consumerConnectionConfig instanceof PreparedClientCert) {
            return ((PreparedClientCert) consumerConnectionConfig).context;
        }
        if (consumerConnectionConfig == null || !consumerConnectionConfig.isTlsEnabled()) {
            return () -> null;
        }
        SslContext context;
        if (consumerConnectionConfig.getClass() == Cert.class && consumerConnectionConfig.getTrustCert() != null) {
            context = getContextCache(url).getClient(consumerConnectionConfig);
        } else {
            context = buildClientSslContext(consumerConnectionConfig);
        }
        return () -> context;
    }

    private static CertManager certManager(URL url) {
        return url.getOrDefaultFrameworkModel().getBeanFactory().getBean(CertManager.class);
    }

    private static int refreshInterval(URL url) {
        return url.getOrDefaultApplicationModel()
                .modelEnvironment()
                .getConfiguration()
                .getInt("dubbo.ssl.refresh-interval-ms", 0);
    }

    public static int handshakeTimeout(URL url) {
        return url.getPositiveParameter("ssl.handshake.timeout", 10000);
    }

    private static boolean hasServerIdentity(URL url) {
        return url.getOrDefaultApplicationModel()
                .getApplicationConfigManager()
                .getSsl()
                .map(config -> config.getServerKeyCertChainPath() != null && config.getServerPrivateKeyPath() != null)
                .orElse(false);
    }

    private static boolean hasClientIdentity(URL url) {
        return url.getOrDefaultApplicationModel()
                .getApplicationConfigManager()
                .getSsl()
                .map(config -> config.getClientKeyCertChainPath() != null && config.getClientPrivateKeyPath() != null)
                .orElse(false);
    }

    private static RefreshingTcpSslContexts refreshingContexts(URL url) {
        return url.getOrDefaultApplicationModel().getBeanFactory().getOrRegisterBean(RefreshingTcpSslContexts.class);
    }

    static SslContext buildClientSslContext(Cert consumerConnectionConfig) {
        SslContextBuilder builder = SslContextBuilder.forClient();
        InputStream clientTrustCertCollectionPath = null;
        InputStream clientCertChainFilePath = null;
        InputStream clientPrivateKeyFilePath = null;
        try {
            clientTrustCertCollectionPath = consumerConnectionConfig.getTrustCertInputStream();
            if (clientTrustCertCollectionPath != null) {
                builder.trustManager(clientTrustCertCollectionPath);
            }
            if (consumerConnectionConfig.getTrustManagerFactory() != null) {
                builder.trustManager(consumerConnectionConfig.getTrustManagerFactory());
            }
            String[] protocols = consumerConnectionConfig.getApplicationProtocols();
            if (protocols.length > 0) {
                builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                        ApplicationProtocolConfig.Protocol.ALPN,
                        ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                        ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                        protocols));
            }

            clientCertChainFilePath = consumerConnectionConfig.getKeyCertChainInputStream();
            clientPrivateKeyFilePath = consumerConnectionConfig.getPrivateKeyInputStream();
            if (clientCertChainFilePath != null && clientPrivateKeyFilePath != null) {
                String password = consumerConnectionConfig.getPassword();
                if (password != null) {
                    builder.keyManager(clientCertChainFilePath, clientPrivateKeyFilePath, password);
                } else {
                    builder.keyManager(clientCertChainFilePath, clientPrivateKeyFilePath);
                }
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not find certificate file or find invalid certificate.", e);
        } finally {
            safeCloseStream(clientTrustCertCollectionPath);
            safeCloseStream(clientCertChainFilePath);
            safeCloseStream(clientPrivateKeyFilePath);
        }
        try {
            return builder.sslProvider(findSslProvider()).build();
        } catch (SSLException e) {
            throw new IllegalStateException("Build SslSession failed.", e);
        }
    }

    private static TcpSslContextCache getContextCache(URL url) {
        return url.getOrDefaultApplicationModel().getBeanFactory().getOrRegisterBean(TcpSslContextCache.class);
    }

    /**
     * Returns OpenSSL if available, otherwise returns the JDK provider.
     */
    private static SslProvider findSslProvider() {
        if (OpenSsl.isAvailable()) {
            logger.debug("Using OPENSSL provider.");
            return SslProvider.OPENSSL;
        }
        if (checkJdkProvider()) {
            logger.debug("Using JDK provider.");
            return SslProvider.JDK;
        }
        throw new IllegalStateException(
                "Could not find any valid TLS provider, please check your dependency or deployment environment, "
                        + "usually netty-tcnative, Conscrypt, or Jetty NPN/ALPN is needed.");
    }

    private static boolean checkJdkProvider() {
        Provider[] jdkProviders = Security.getProviders("SSLContext.TLS");
        return (jdkProviders != null && jdkProviders.length > 0);
    }

    private static void safeCloseStream(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException e) {
            logger.warn(TRANSPORT_FAILED_CLOSE_STREAM, "", "", "Failed to close a stream.", e);
        }
    }
}
