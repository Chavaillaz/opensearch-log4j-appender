package com.chavaillaz.appender.log4j.opensearch;

import static com.chavaillaz.appender.log4j.opensearch.OpensearchApiKeyHelper.createApiKey;
import static com.chavaillaz.appender.log4j.opensearch.OpensearchUtils.createClient;
import static java.net.InetAddress.getLocalHost;
import static java.time.Duration.ofSeconds;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.apache.logging.log4j.Level.INFO;
import static org.apache.logging.log4j.LogManager.getRootLogger;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import javax.net.ssl.SSLContext;

import org.apache.hc.core5.http.io.HttpRequestHandler;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.search.Hit;
import org.opensearch.testcontainers.OpenSearchContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import com.chavaillaz.appender.DeliveryMetrics;

@DisplayName("OpensearchAppender")
class OpensearchAppenderTest {

    public static final boolean URL_TRUSTED = true;
    public static final DockerImageName IMAGE = DockerImageName
            .parse("opensearchproject/opensearch")
            .withTag("3.10.0");

    // A single cluster for every test, starting one taking most of their time
    private static final OpenSearchContainer<?> CONTAINER = new OpenSearchContainer<>(IMAGE);

    protected static OpensearchAppender createAppender(String url, String username, String password) throws Exception {
        OpensearchAppender.Builder builder = OpensearchAppender.builder();
        builder.setName("my-appender");
        builder.setApplication("my-application");
        builder.setHost(getLocalHost().getHostName());
        builder.setUrl(url);
        builder.setUrlTrusted(URL_TRUSTED);
        builder.setUser(username);
        builder.setPassword(password);
        builder.setFlushInterval(500);
        builder.setFlushThreshold(5);
        return builder.build();
    }

    protected static List<OpensearchLog> searchLog(OpenSearchClient client, String index, String id) throws IOException {
        return client.search(search -> search
                                .index(index + "*")
                                .query(query -> query
                                        .match(term -> term
                                                .field("logmessage")
                                                .query(value -> value.stringValue(id)))),
                        OpensearchLog.class)
                .hits()
                .hits()
                .stream()
                .map(Hit::source)
                .toList();
    }

    @BeforeAll
    static void startContainer() {
        CONTAINER.withSecurityEnabled();
        CONTAINER.withCopyFileToContainer(
                MountableFile.forClasspathResource("opensearch-security/config.yml"),
                "/usr/share/opensearch/config/opensearch-security/config.yml"
        );
        CONTAINER.start();
    }

    @AfterAll
    static void stopContainer() {
        CONTAINER.stop();
    }

    @Test
    @DisplayName("Ships an event to the cluster with its fields, its MDC entries and its stack trace")
    void systemTestWithOpensearch() throws Exception {
        // Given
        String id = UUID.randomUUID().toString();
        String logger = getRootLogger().getClass().getCanonicalName();
        OpenSearchClient client = new OpenSearchClient(createClient(CONTAINER.getHttpHostAddress(), URL_TRUSTED, CONTAINER.getUsername(), CONTAINER.getPassword())._transport());
        OpenSearchClient apiClient = new OpenSearchClient(createClient(CONTAINER.getHttpHostAddress(), URL_TRUSTED, createApiKey(client))._transport());
        OpensearchAppender appender = createAppender(CONTAINER.getHttpHostAddress(), CONTAINER.getUsername(), CONTAINER.getPassword());
        ThreadContext.put("key", "value");

        // When
        appender.start();
        Log4jLogEvent event = Log4jLogEvent.newBuilder()
                .setMessage(new SimpleMessage(id))
                .setLoggerFqcn(logger)
                .setThrown(new RuntimeException())
                .setLevel(INFO)
                .build();
        appender.append(event);
        Thread.sleep(ofSeconds(5));
        appender.stop();

        // Then
        List<OpensearchLog> logs = searchLog(apiClient, appender.getLogConfiguration().getIndex(), id);
        assertThat(logs).hasSize(1);
        OpensearchLog log = logs.get(0);
        assertThat(log.host()).isEqualTo(appender.getLogConfiguration().getHost());
        assertThat(log.environment()).isEqualTo(appender.getLogConfiguration().getEnvironment());
        assertThat(log.application()).isEqualTo(appender.getLogConfiguration().getApplication());
        assertThat(log.logger()).isEqualTo(logger);
        assertThat(log.level()).isEqualTo(INFO.toString());
        assertThat(log.logmessage()).isEqualTo(id);
        assertThat(log.key()).isEqualTo("value");
        assertThat(log.stacktrace()).isNotNull();
    }

    @Test
    @DisplayName("Ships an event to a data stream")
    void testDataStream() throws Exception {
        // Given: a data stream dating its documents with the date of their event
        String index = "my-logs";
        OpenSearchClient client = new OpenSearchClient(createClient(CONTAINER.getHttpHostAddress(), URL_TRUSTED, CONTAINER.getUsername(), CONTAINER.getPassword())._transport());
        client.indices().putIndexTemplate(template -> template
                .name(index)
                .indexPatterns(index)
                .dataStream(stream -> stream
                        .timestampField(field -> field.name("datetime"))));
        OpensearchAppender appender = OpensearchAppender.builder()
                .setName("my-appender")
                .setUrl(CONTAINER.getHttpHostAddress())
                .setUrlTrusted(URL_TRUSTED)
                .setUser(CONTAINER.getUsername())
                .setPassword(CONTAINER.getPassword())
                .setIndex(index)
                .setCloseTimeout(30_000)
                .build();
        appender.start();

        // When
        appender.append(Log4jLogEvent.newBuilder()
                .setMessage(new SimpleMessage("message"))
                .setLevel(INFO)
                .build());
        appender.stop();

        // Then
        client.indices().refresh(refresh -> refresh.index(index));
        assertThat(client.count(count -> count.index(index)).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Presents the certificate of the JVM to a cluster asking for one")
    void testCertificateOfTheJvm(@TempDir Path directory) throws Exception {
        // Given: a JVM with a certificate, the only one the node accepts
        SSLContext sslContext = FakeNode.createSslContext(directory, "localhost");
        SSLContext initial = SSLContext.getDefault();
        SSLContext.setDefault(sslContext);
        CountDownLatch received = new CountDownLatch(1);
        HttpRequestHandler handler = (request, response, context) -> {
            received.countDown();
            response.setEntity(FakeNode.SUCCESS);
        };
        try (FakeNode node = new FakeNode(handler, sslContext, true)) {
            OpensearchAppender.Builder builder = OpensearchAppender.builder();
            builder.setName("my-appender");
            builder.setUrl(node.url());
            builder.setFlushThreshold(1);
            OpensearchAppender appender = builder.build();
            appender.start();

            // When
            appender.append(Log4jLogEvent.newBuilder()
                    .setMessage(new SimpleMessage("message"))
                    .setLevel(INFO)
                    .build());

            // Then
            assertThat(received.await(30, SECONDS)).isTrue();
            appender.stop();
        } finally {
            SSLContext.setDefault(initial);
        }
    }

    @ParameterizedTest(name = "with the root logger at {0}")
    @ValueSource(strings = {"INFO", "DEBUG", "TRACE"})
    @DisplayName("Sends an event alone, without what the client logs as it sends it")
    void testLogsOfTheClientAreLeftOut(String level) throws Exception {
        // Given: an appender receiving every log, and a node whose answer the client logs a warning about
        HttpRequestHandler handler = (request, response, context) -> {
            response.setHeader("Set-Cookie", "session=1; Domain=example.com");
            response.setEntity(FakeNode.SUCCESS);
        };
        try (FakeNode node = new FakeNode(handler)) {
            OpensearchAppender appender = createAppender(node.url(), "user", "password");
            appender.start();
            LoggerConfig root = LoggerContext.getContext(false).getConfiguration().getRootLogger();
            root.removeAppender("Console");
            root.addAppender(appender, null, null);
            Configurator.setRootLevel(Level.valueOf(level));

            // When
            LogManager.getLogger("application").info("message");
            appender.stop();

            // Then: the only event the appender was left with, sent or not
            DeliveryMetrics metrics = appender.getMetrics();
            assertThat(metrics.transmittedDocuments() + metrics.droppedDocuments()).isEqualTo(1);
        } finally {
            Configurator.reconfigure();
        }
    }

    @ParameterizedTest(name = "{1} of {0} on {2}: {3}")
    @CsvSource({
            "org.apache.hc.client5.http.headers, DEBUG, main, false",
            "org.opensearch.client.transport.httpclient5.ApacheHttpClient5Transport, DEBUG, main, false",
            "jakarta.json.spi.JsonProvider, DEBUG, main, false",
            "org.apache.hc.client5.http.protocol.ResponseProcessCookies, INFO, main, true",
            "org.apache.hc.client5.http.protocol.ResponseProcessCookies, WARN, log-delivery-client-elasticsearch-1, false",
            "jdk.event.security, DEBUG, main, true",
            "jdk.event.security, DEBUG, log-delivery-client-opensearch-1, false",
            "application, INFO, log-delivery-client-opensearch-1, true",
            "application, TRACE, main, true"
    })
    @DisplayName("Sends what an application logs, from INFO on for the libraries and the threads of the client")
    void testLogsOfTheApplicationAreSent(String logger, String level, String thread, boolean sent) throws Exception {
        // Given
        try (FakeNode node = new FakeNode((request, response, context) -> response.setEntity(FakeNode.SUCCESS))) {
            OpensearchAppender appender = createAppender(node.url(), "user", "password");
            appender.start();

            // When
            appender.append(Log4jLogEvent.newBuilder()
                    .setLoggerName(logger)
                    .setLevel(Level.valueOf(level))
                    .setThreadName(thread)
                    .setMessage(new SimpleMessage("message"))
                    .build());
            appender.stop();

            // Then
            assertThat(appender.getMetrics().transmittedDocuments()).isEqualTo(sent ? 1 : 0);
        }
    }

}
