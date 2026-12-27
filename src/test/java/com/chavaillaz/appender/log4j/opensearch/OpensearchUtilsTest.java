package com.chavaillaz.appender.log4j.opensearch;

import static com.chavaillaz.appender.log4j.opensearch.OpensearchUtils.answerTimeout;
import static com.chavaillaz.appender.log4j.opensearch.OpensearchUtils.createClient;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.stream.Stream;

import org.apache.hc.core5.util.Timeout;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;

import com.chavaillaz.appender.DeliveryOptions;

@DisplayName("OpensearchUtils")
class OpensearchUtilsTest {

    @Test
    @DisplayName("Creates a client with neither a user nor an API key")
    void testCreateClientWithoutCredentials() throws Exception {
        // Given: a cluster without security, reached with neither a user nor an API key
        OpensearchConfiguration configuration = OpensearchConfiguration.builder()
                .url("http://localhost:9200")
                .build();

        // When
        OpenSearchAsyncClient client = createClient(configuration);

        // Then
        assertThat(client).isNotNull();
        client._transport().close();
    }

    @Test
    @DisplayName("Creates a client for a user whose password is left empty")
    void testCreateClientWithoutPassword() throws Exception {
        // Given: a user whose password is left empty
        OpensearchConfiguration configuration = OpensearchConfiguration.builder()
                .url("http://localhost:9200")
                .user("admin")
                .build();

        // When
        OpenSearchAsyncClient client = createClient(configuration);

        // Then
        assertThat(client).isNotNull();
        client._transport().close();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"https://shop:s3cret@localhost:9200", "https://s3cret@localhost:9200", "shop:s3cret@localhost"})
    @DisplayName("Refuses an address with credentials without printing them")
    void testAddressWithCredentials(String url) {
        // Given
        OpensearchConfiguration configuration = OpensearchConfiguration.builder()
                .url(url)
                .build();

        // When / Then
        assertThatIllegalArgumentException()
                .isThrownBy(() -> createClient(configuration))
                .withMessage("Invalid URL of OpenSearch: the credentials go to User and Password, or ApiKey")
                .withNoCause();
    }

    @ParameterizedTest(name = "{0} for {1}")
    @MethodSource("answerTimeouts")
    @DisplayName("Waits for an answer a little less than the library does")
    void testAnswerTimeout(Timeout expected, @Nullable Duration transmissionTimeout) {
        // Given
        DeliveryOptions options = DeliveryOptions.builder()
                .transmissionTimeout(transmissionTimeout)
                .build();

        // When
        Timeout timeout = answerTimeout(options);

        // Then
        assertThat(timeout).isEqualTo(expected);
    }

    static Stream<Arguments> answerTimeouts() {
        return Stream.of(
                Arguments.of(Timeout.ofSeconds(48), Duration.ofMinutes(1)),
                Arguments.of(Timeout.ofMicroseconds(800), Duration.ofMillis(1)),
                // Without a limit, or with one the client could not add to the current time
                Arguments.of(Timeout.ofMinutes(1), null),
                Arguments.of(Timeout.ofDays(292), ChronoUnit.FOREVER.getDuration()));
    }

}
