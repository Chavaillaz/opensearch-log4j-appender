package com.chavaillaz.appender.log4j.opensearch;

import static com.chavaillaz.appender.log4j.opensearch.OpensearchApiKeyHelper.createApiKey;
import static com.chavaillaz.appender.log4j.opensearch.OpensearchUtils.createClient;
import static java.net.InetAddress.getLocalHost;
import static java.time.Duration.ofSeconds;
import static java.util.concurrent.TimeUnit.MINUTES;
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
import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.search.Hit;
import org.opensearch.testcontainers.OpenSearchContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

@DisplayName("OpensearchAppender")
class OpensearchAppenderTest {

    public static final boolean URL_TRUSTED = true;
    public static final DockerImageName IMAGE = DockerImageName
            .parse("opensearchproject/opensearch")
            .withTag("3.10.0");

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

    @Test
    // The cluster starts within the test, its image being pulled on the first run of a runner
    @Timeout(value = 10, unit = MINUTES)
    @DisplayName("Ships an event to the cluster with its fields, its MDC entries and its stack trace")
    void systemTestWithOpensearch() throws Exception {
        try (OpenSearchContainer<?> container = new OpenSearchContainer<>(IMAGE)) {
            container.withSecurityEnabled();
            container.withCopyFileToContainer(
                    MountableFile.forClasspathResource("opensearch-security/config.yml"),
                    "/usr/share/opensearch/config/opensearch-security/config.yml"
            );
            container.start();

            // Given
            String id = UUID.randomUUID().toString();
            String logger = getRootLogger().getClass().getCanonicalName();
            OpenSearchClient client = new OpenSearchClient(createClient(container.getHttpHostAddress(), URL_TRUSTED, container.getUsername(), container.getPassword())._transport());
            OpenSearchClient apiClient = new OpenSearchClient(createClient(container.getHttpHostAddress(), URL_TRUSTED, createApiKey(client))._transport());
            OpensearchAppender appender = createAppender(container.getHttpHostAddress(), container.getUsername(), container.getPassword());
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
    }

    @Test
    @DisplayName("Presents the certificate of the JVM to a cluster asking for one")
    void testCertificateOfTheJvm(@TempDir Path directory) throws Exception {
        // Given: a JVM with a certificate, the only one the node accepts
        SSLContext sslContext = FakeNode.createSslContext(directory);
        SSLContext initial = SSLContext.getDefault();
        SSLContext.setDefault(sslContext);
        CountDownLatch received = new CountDownLatch(1);
        HttpRequestHandler handler = (request, response, context) -> {
            received.countDown();
            response.setEntity(FakeNode.SUCCESS);
        };
        try (FakeNode node = new FakeNode(handler, sslContext)) {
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

}
