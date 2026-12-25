package com.chavaillaz.appender.log4j.opensearch;

import static com.chavaillaz.appender.log4j.opensearch.OpensearchUtils.answerTimeout;
import static com.chavaillaz.appender.log4j.opensearch.OpensearchUtils.createClient;
import static com.chavaillaz.appender.log4j.opensearch.RequestCancellation.cancellable;
import static java.time.OffsetDateTime.now;
import static java.util.concurrent.CompletableFuture.completedFuture;

import java.io.IOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.apache.hc.core5.http.HttpStatus;
import org.jspecify.annotations.Nullable;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch._types.ErrorResponse;
import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.transport.httpclient5.ResponseException;

import com.chavaillaz.appender.TransmissionResult;
import com.chavaillaz.appender.log4j.AbstractBatchLogDelivery;

/**
 * Implementation of logs transmission for OpenSearch, through its asynchronous client: a bulk request holds
 * no thread while waiting for its answer, which completes the future the library handles.
 */
public class OpensearchLogDelivery extends AbstractBatchLogDelivery<OpensearchConfiguration> {

    /**
     * Bytes the action preceding each document adds to a bulk request, the name of the index aside:
     * {@code {"create":{"_index":""}}} and the line feeds ending both lines.
     */
    private static final int ACTION_OVERHEAD = 26;

    private final OpenSearchAsyncClient client;

    /**
     * The threads of the client this delivery creates, interrupted on close, unlike those of a client given to it.
     */
    private final Queue<Thread> clientThreads = new ConcurrentLinkedQueue<>();

    /**
     * The length of the name of the index the documents are sent to, taken once, a date suffix keeping it
     * the same from one day to the next.
     */
    private final int indexNameLength;

    /**
     * Creates a new logs delivery handler for OpenSearch.
     *
     * @param configuration The configuration to use
     */
    public OpensearchLogDelivery(OpensearchConfiguration configuration) {
        super(configuration);
        this.client = createClient(configuration, clientThreads::add);
        this.indexNameLength = configuration.generateIndexName(now()).length();
    }

    /**
     * Creates a new logs delivery handler for OpenSearch.
     *
     * @param configuration The configuration to use
     * @param client        The asynchronous OpenSearch client to use, whose transport is closed along with this
     *                      delivery, and whose requests should fail by themselves when never answered, for their
     *                      connections to serve again
     */
    public OpensearchLogDelivery(OpensearchConfiguration configuration, OpenSearchAsyncClient client) {
        super(configuration);
        this.client = client;
        this.indexNameLength = configuration.generateIndexName(now()).length();
    }

    @Override
    protected CompletableFuture<TransmissionResult<Map<String, Object>>> sendBulk(List<Map<String, Object>> documents) {
        return new RequestSplitting<>(documents, this::sendRequest, OpensearchLogDelivery::isTooLarge,
                answerTimeout(getConfiguration().getDeliveryOptions()), System::nanoTime).send();
    }

    /**
     * Sends documents in a single bulk request.
     *
     * @param documents The documents to send
     * @return The future of the outcome, whose cancellation ends the request
     */
    private CompletableFuture<TransmissionResult<Map<String, Object>>> sendRequest(List<Map<String, Object>> documents) {
        try {
            BulkRequest.Builder builder = new BulkRequest.Builder();
            for (Map<String, Object> document : documents) {
                String index = indexOf(document);
                // Created rather than indexed, the only operation a data stream accepts
                builder.operations(operation -> operation
                        .create(action -> action
                                .index(index)
                                .document(document)));
            }

            // Completed by a thread of the client once answered, the library handling the result on its own
            CompletableFuture<BulkResponse> request = cancellable(() -> client.bulk(builder.build()));
            CompletableFuture<TransmissionResult<Map<String, Object>>> result = request
                    .thenApply(response -> toResult(documents, response));
            // Cancelled by the library giving up on the transmission, which does not reach the request by itself
            result.whenComplete((outcome, failure) -> request.cancel(true));
            return result;
        } catch (Exception e) {
            // Logged with its cause and retried by the library
            return completedFuture(TransmissionResult.failure(e));
        }
    }

    /**
     * Tells whether a request failed because of its size, past the one OpenSearch accepts, or a proxy in front of it,
     * which answers in a format of its own.
     * <p>
     * A proxy may close the connection along with its answer, and the client find it closed as it sends the rest of the
     * request, before it reads the answer. The JDK then fails with a plain {@link IOException}, "Broken pipe" for
     * instance, the other failures of a connection having a type of their own.
     *
     * @param failure The failure of the request, as the transport of this appender reports it, or another one, such as
     *                the one for AWS, of a client given to this delivery
     * @return {@code true} if it did, or was cut short that way
     */
    static boolean isTooLarge(Throwable failure) {
        return switch (failure) {
            case ResponseException exception -> exception.status() == HttpStatus.SC_REQUEST_TOO_LONG;
            case OpenSearchException exception -> exception.status() == HttpStatus.SC_REQUEST_TOO_LONG;
            default -> failure.getClass() == IOException.class;
        };
    }

    /**
     * The index a document goes to, suffixed with the date of its event in the default time zone of the system,
     * rather than the date it is sent at: a document logged just before midnight, or retried after it, belongs
     * with the others of its day. A document without a {@code datetime} field in the ISO-8601 format, which a
     * converter of its own may leave out, is dated when sent.
     *
     * @param document The document to send
     * @return The name of its index
     */
    String indexOf(Map<String, Object> document) {
        OpensearchConfiguration configuration = getConfiguration();
        if (configuration.getIndexSuffix() == null) {
            return configuration.getIndex();
        }
        OffsetDateTime date = null;
        if (document.get("datetime") instanceof String datetime) {
            try {
                date = OffsetDateTime.parse(datetime).atZoneSameInstant(ZoneId.systemDefault()).toOffsetDateTime();
            } catch (DateTimeParseException e) {
                // Written by a converter of its own in another format
            }
        }
        return configuration.generateIndexName(date != null ? date : now());
    }

    /**
     * Turns the response to a bulk request into the outcome of its transmission: only the documents
     * OpenSearch rejected, for a mapping conflict or a full queue for instance, are retried, the others
     * being created already, and all of them are when the response does not tell them apart.
     *
     * @param documents The documents sent, in the order of the request
     * @param response  The response to the request
     * @return The outcome of the transmission
     */
    static TransmissionResult<Map<String, Object>> toResult(List<Map<String, Object>> documents, BulkResponse response) {
        if (!response.errors()) {
            return TransmissionResult.success();
        }
        List<BulkResponseItem> items = response.items();
        if (items.size() != documents.size()) {
            return TransmissionResult.failure(new IllegalStateException(
                    "OpenSearch answered " + items.size() + " items to a bulk of " + documents.size() + " documents"));
        }
        if (items.stream().allMatch(item -> item.error() == null)) {
            return TransmissionResult.failure(new IllegalStateException(
                    "OpenSearch reported errors for a bulk without naming the documents in error"));
        }

        List<Map<String, Object>> rejected = new ArrayList<>();
        BulkResponseItem firstRejection = null;
        for (int i = 0; i < items.size(); i++) {
            BulkResponseItem item = items.get(i);
            // A conflict tells that the document is there already, under the _id an ingest pipeline gives it
            if (item.error() != null && item.status() != HttpStatus.SC_CONFLICT) {
                rejected.add(documents.get(i));
                if (firstRejection == null) {
                    firstRejection = item;
                }
            }
        }
        if (firstRejection == null) {
            return TransmissionResult.success();
        }

        BulkResponseItem rejection = firstRejection;
        OpenSearchException cause = new OpenSearchException(ErrorResponse.of(error -> error
                .error(rejection.error())
                .status(rejection.status())));
        return rejected.size() == documents.size()
                ? TransmissionResult.failure(cause)
                : TransmissionResult.partialFailure(rejected, cause);
    }

    /**
     * {@inheritDoc}
     * <p>
     * Counts the action preceding the document in a bulk request as well.
     */
    @Override
    protected long estimateDocumentSize(Map<String, Object> document) {
        return super.estimateDocumentSize(document) + ACTION_OVERHEAD + indexNameLength;
    }

    @Override
    public void close(@Nullable Duration timeout) throws IOException {
        try {
            super.close(timeout);
        } finally {
            // Ends the connections at once, for which HttpClient waits up to five seconds otherwise
            clientThreads.forEach(Thread::interrupt);
            client._transport().close();
        }
    }

}
