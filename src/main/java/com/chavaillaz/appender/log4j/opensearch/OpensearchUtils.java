package com.chavaillaz.appender.log4j.opensearch;

import static org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder.DEFAULT_MAX_CONN_PER_ROUTE;

import java.net.URISyntaxException;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;

import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.CredentialsProvider;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.nio.AsyncClientConnectionManager;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.HttpsSupport;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.client5.http.ssl.TrustAllStrategy;
import org.apache.hc.core5.concurrent.DefaultThreadFactory;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.URIScheme;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.http.nio.ssl.TlsStrategy;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.Timeout;
import org.apache.logging.log4j.core.net.ssl.SslConfiguration;
import org.jspecify.annotations.Nullable;
import org.opensearch.client.json.jackson3.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;

import com.chavaillaz.appender.DeliveryOptions;

/**
 * OpenSearch specific utility methods.
 */
public final class OpensearchUtils {

    /**
     * The time a connection has to open, and as much for its TLS handshake. The OpenSearch client gives them a
     * second each: too short for a slow handshake, and for a machine out of reach for a minute, the attempts to
     * send a document being over, and the document discarded, before it is back.
     */
    private static final Timeout CONNECT_TIMEOUT = Timeout.ofSeconds(10);

    /**
     * The start of the name of the threads of a client, by which the appender knows what its own one logs. Those
     * of the appender for Elasticsearch start alike, for neither to send what the client of the other logs.
     */
    static final String THREAD_PREFIX = "log-delivery-client-";

    private OpensearchUtils() {
        // Static methods only
    }

    /**
     * Creates a new asynchronous OpenSearch client, authenticating with the API key, or the user when there is
     * none, or not at all for a cluster without security. It sends as many requests at once as the delivery
     * options allow transmissions, each failing without an answer a little before the library gives up on it.
     *
     * @param configuration The configuration to use
     * @return The OpenSearch client with the given configuration
     */
    public static OpenSearchAsyncClient createClient(OpensearchConfiguration configuration) {
        return createClient(configuration, thread -> {});
    }

    /**
     * Creates a new asynchronous OpenSearch client, as {@link #createClient(OpensearchConfiguration)} does.
     *
     * @param configuration The configuration to use
     * @param threads       The recipient of its threads, each as it is created
     * @return The OpenSearch client with the given configuration
     */
    static OpenSearchAsyncClient createClient(OpensearchConfiguration configuration, Consumer<Thread> threads) {
        String url = configuration.getUrl();
        if (url == null) {
            throw new IllegalArgumentException("No URL of OpenSearch provided");
        }
        TlsStrategy tlsStrategy = createTlsStrategy(configuration.isUrlTrusted(), configuration.getSsl());
        DeliveryOptions options = configuration.getDeliveryOptions();
        int connections = Math.max(options.maxConcurrentTransmissions(), DEFAULT_MAX_CONN_PER_ROUTE);
        Timeout timeout = answerTimeout(options);
        String apiKey = configuration.getApiKey();
        String user = configuration.getUser();
        if (apiKey != null && !apiKey.isBlank()) {
            return createClient(url, tlsStrategy, connections, timeout, threads, null, apiKeyAuthorization(apiKey));
        } else if (user != null) {
            return createClient(url, tlsStrategy, connections, timeout, threads, userCredentials(url, user, configuration.getPassword()));
        } else {
            return createClient(url, tlsStrategy, connections, timeout, threads, null);
        }
    }

    /**
     * Creates a new asynchronous OpenSearch client without authentication, for a cluster without security.
     *
     * @param url     The URL of the OpenSearch instance to reach
     * @param trusted Whether to trust any certificate OpenSearch presents, without verifying its host name either
     * @return The OpenSearch client with the given configuration
     */
    public static OpenSearchAsyncClient createClient(String url, boolean trusted) {
        return createClient(url, createTlsStrategy(trusted, null), DEFAULT_MAX_CONN_PER_ROUTE, Timeout.DISABLED,
                thread -> {}, null);
    }

    /**
     * Creates a new asynchronous OpenSearch client.
     *
     * @param url      The URL of the OpenSearch instance to reach
     * @param trusted  Whether to trust any certificate OpenSearch presents, without verifying its host name either
     * @param username The username to authenticate
     * @param password The password corresponding to the given username, or {@code null} for none
     * @return The OpenSearch client with the given configuration
     */
    public static OpenSearchAsyncClient createClient(String url, boolean trusted, String username, @Nullable String password) {
        return createClient(url, createTlsStrategy(trusted, null), DEFAULT_MAX_CONN_PER_ROUTE, Timeout.DISABLED,
                thread -> {}, userCredentials(url, username, password));
    }

    /**
     * Creates a new asynchronous OpenSearch client.
     *
     * @param url     The URL of the OpenSearch instance to reach
     * @param trusted Whether to trust any certificate OpenSearch presents, without verifying its host name either
     * @param apiKey  The encoded API key to authenticate
     * @return The OpenSearch client with the given configuration
     */
    public static OpenSearchAsyncClient createClient(String url, boolean trusted, String apiKey) {
        return createClient(url, createTlsStrategy(trusted, null), DEFAULT_MAX_CONN_PER_ROUTE, Timeout.DISABLED,
                thread -> {}, null, apiKeyAuthorization(apiKey));
    }

    /**
     * Creates a new asynchronous OpenSearch client, whose requests give their connection back when they are
     * cancelled.
     *
     * @param url         The URL of the OpenSearch instance to reach
     * @param tlsStrategy The strategy opening its connections over TLS
     * @param connections The number of connections, each serving a request at a time
     * @param timeout     The time a request waits for its answer before failing, if any
     * @param threads     The recipient of its threads, each as it is created
     * @param credentials The credentials to answer the challenge of OpenSearch with, or {@code null} for none
     * @param headers     The headers of every request
     * @return The OpenSearch client with the given configuration
     */
    private static OpenSearchAsyncClient createClient(String url, TlsStrategy tlsStrategy, int connections, Timeout timeout,
                                                      Consumer<Thread> threads,
                                                      @Nullable CredentialsProvider credentials, Header... headers) {
        String path = toPath(url);
        return new OpenSearchAsyncClient(ApacheHttpClient5TransportBuilder
                .builder(toHost(url))
                .setPathPrefix(path.isEmpty() ? "/" : path)
                .setMapper(getJsonMapper())
                .setHttpClientConfigCallback(httpClient -> {
                    RequestCancellation.addTo(httpClient);
                    EarlyAnswer.addTo(httpClient);
                    ThreadFactory factory = new DefaultThreadFactory(THREAD_PREFIX + "opensearch", true);
                    return httpClient
                            .setThreadFactory(task -> {
                                Thread thread = factory.newThread(task);
                                threads.accept(thread);
                                return thread;
                            })
                            .setDefaultCredentialsProvider(credentials)
                            .setConnectionManager(createConnectionManager(tlsStrategy, connections, timeout));
                })
                .setDefaultHeaders(headers)
                .build());
    }

    /**
     * Creates a new JSON mapper using Jackson 3.
     *
     * @return The mapper turning the documents into JSON
     */
    public static JacksonJsonpMapper getJsonMapper() {
        return new JacksonJsonpMapper();
    }

    /**
     * Creates a new client connection manager.
     *
     * @param trustAll Whether to trust any certificate, without verifying the host name either
     * @return The connection manager, verifying certificates and host names as the JVM does by default unless
     *         trusting all of them
     * @throws GeneralSecurityException If there is an issue creating the SSL context
     */
    public static AsyncClientConnectionManager getClientConnectionManager(boolean trustAll) throws GeneralSecurityException {
        return createConnectionManager(getTlsStrategy(trustAll, null), DEFAULT_MAX_CONN_PER_ROUTE, Timeout.DISABLED);
    }

    /**
     * Gets the strategy opening the connections over TLS.
     *
     * @param trustAll Whether to trust any certificate, without verifying the host name either
     * @param ssl      The SSL configuration to use otherwise, or {@code null} for the one of the JVM
     * @return The TLS strategy
     * @throws GeneralSecurityException If there is an issue creating the SSL context
     */
    private static TlsStrategy getTlsStrategy(boolean trustAll, @Nullable SslConfiguration ssl)
            throws GeneralSecurityException {
        return trustAll
                // HttpClient alone verifies the host name, and accepts any, where the JDK would refuse another one
                ? new DefaultClientTlsStrategy(SSLContexts.custom()
                        .loadTrustMaterial(null, TrustAllStrategy.INSTANCE)
                        .build(), HostnameVerificationPolicy.CLIENT, NoopHostnameVerifier.INSTANCE)
                // Given a verifier, HttpClient verifies the host name itself, rather than leave it to the JDK alone, which
                // its versions 5.6 to 5.6.3 do not ask to (CVE-2026-71290)
                : new DefaultClientTlsStrategy(getSslContext(ssl), HttpsSupport.getDefaultHostnameVerifier());
    }

    /**
     * Gets the SSL context verifying the certificates of OpenSearch, with the authorities to trust.
     *
     * @param ssl The SSL configuration to take it from, or {@code null} for the one of the JVM
     * @return The SSL context
     * @throws GeneralSecurityException If the JDK cannot create its own one
     */
    private static SSLContext getSslContext(@Nullable SslConfiguration ssl) throws GeneralSecurityException {
        SSLContext context = ssl != null ? ssl.getSslContext() : null;
        // Log4j2 holds none when it could not even create the one of the JVM, which then fails here, saying why
        return context != null ? context : SSLContext.getDefault();
    }

    /**
     * Creates the strategy opening the connections of a client over TLS.
     *
     * @param trustAll Whether to trust any certificate, without verifying the host name either
     * @param ssl      The SSL configuration to use otherwise, or {@code null} for the one of the JVM
     * @return The TLS strategy
     * @throws IllegalStateException If the JDK cannot create the SSL context
     */
    private static TlsStrategy createTlsStrategy(boolean trustAll, @Nullable SslConfiguration ssl) {
        try {
            return getTlsStrategy(trustAll, ssl);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("No SSL context could be created", e);
        }
    }

    /**
     * Creates the connection manager of a client, with a connect timeout, which the OpenSearch client only gives the
     * one it builds itself.
     *
     * @param tlsStrategy The strategy opening its connections over TLS
     * @param connections The number of connections, each serving a request at a time
     * @param timeout     The time a request waits for its answer before failing, if any
     * @return The connection manager
     */
    private static AsyncClientConnectionManager createConnectionManager(TlsStrategy tlsStrategy, int connections, Timeout timeout) {
        PoolingAsyncClientConnectionManagerBuilder builder = PoolingAsyncClientConnectionManagerBuilder.create()
                .setTlsStrategy(tlsStrategy)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(CONNECT_TIMEOUT)
                        .setSocketTimeout(timeout)
                        .build())
                .setMaxConnPerRoute(connections)
                .setMaxConnTotal(connections);
        try {
            // Giving up on a request closes its connection, which must serve no other one: since HttpClient 5.7, those
            // over HTTP/2 share theirs by default
            builder.setMessageMultiplexing(false);
        } catch (NoSuchMethodError e) {
            // HttpClient before 5.5, which an application may bring, never shares a connection
        }
        return builder.build();
    }

    /**
     * Gets how long a request waits for its answer: 80% of the time the library gives its transmission, for it
     * to fail with a cause of its own rather than being given up on.
     *
     * @param options The delivery options
     * @return The time to wait, a minute when the library waits indefinitely
     */
    static Timeout answerTimeout(DeliveryOptions options) {
        Duration timeout = options.transmissionTimeout();
        if (timeout == null) {
            return Timeout.ofMinutes(1);
        }
        // Within a year, as the library counts it, since the client adds it to the current time
        Duration bounded = timeout.compareTo(Duration.ofDays(365)) < 0 ? timeout : Duration.ofDays(365);
        return Timeout.of(bounded.multipliedBy(8).dividedBy(10));
    }

    /**
     * Parses the address of OpenSearch.
     *
     * @param url The address, in the format {@code scheme://host:port}, the scheme defaulting to {@code http},
     *            followed by the path a proxy serves OpenSearch under, if any
     * @return The host to send the requests to
     * @throws IllegalArgumentException If the address is not in that format
     */
    private static HttpHost toHost(String url) {
        if (url.contains("@")) {
            // Without the address, whose credentials would be printed
            throw new IllegalArgumentException("Invalid URL of OpenSearch: the credentials go to User and Password, or ApiKey");
        }
        String path = toPath(url);
        try {
            // No colon before the path, for the scheme of http:/localhost not to be taken for the host, and no double
            // slash in it, for what follows not to be taken for another host by HttpClient
            if (!url.matches("([^/]*://)?[^/]*([^/:]/[^?#\\s]*)?") || path.contains("//")) {
                throw new URISyntaxException(url, "Expected a host, and only a path after it");
            }
            return HttpHost.create(url.substring(0, url.length() - path.length()));
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid URL of OpenSearch: " + url, e);
        }
    }

    /**
     * Gets the path of the address of OpenSearch, what follows the scheme, if any, and the host.
     *
     * @param url The address
     * @return The path, empty for none
     */
    private static String toPath(String url) {
        return url.replaceFirst("^([^/]*://)?[^/]*", "");
    }

    /**
     * Creates the credentials of the given user, for the host of the given address alone: the client would also give
     * them to another one a request is redirected to. They remain valid for any port of that host, as a proxy may
     * redirect the requests to TLS, but not without TLS when the address names it.
     *
     * @param url      The URL of the OpenSearch instance to reach
     * @param username The username to authenticate
     * @param password The password corresponding to the given username, or {@code null} for none
     * @return The provider of the credentials
     */
    static CredentialsProvider userCredentials(String url, String username, @Nullable String password) {
        HttpHost host = toHost(url);
        String scheme = URIScheme.HTTPS.same(host.getSchemeName()) ? host.getSchemeName() : null;
        BasicCredentialsProvider credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(
                new AuthScope(scheme, host.getHostName(), -1, null, null),
                new UsernamePasswordCredentials(username, password != null ? password.toCharArray() : new char[0])
        );
        return credentialsProvider;
    }

    /**
     * Creates the header authenticating with the given API key.
     *
     * @param apiKey The encoded API key to authenticate
     * @return The authorization header
     */
    private static Header apiKeyAuthorization(String apiKey) {
        return new BasicHeader("Authorization", "ApiKey " + apiKey);
    }

}
