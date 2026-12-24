package com.chavaillaz.appender.log4j.opensearch;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.core5.concurrent.CancellableDependency;
import org.apache.hc.core5.concurrent.ComplexCancellable;

/**
 * Has the cancellation of a request end its exchange with the node, closing their connection.
 * <p>
 * The OpenSearch client does not pass the cancellation of the future it returns on to the HTTP client: a node
 * sending something now and then, without ever completing its answer, would hold the connection for good. The
 * cancellation fails the exchange here, at once or as soon as it begins, the opening of a connection ending by
 * itself.
 */
final class RequestCancellation {

    /**
     * The name of the attribute of a request holding what cancels its exchange.
     */
    private static final String EXCHANGE = RequestCancellation.class.getName();

    /**
     * What cancels the exchange of the request the current thread is sending.
     */
    private static final ThreadLocal<CancellableDependency> CURRENT = new ThreadLocal<>();

    private RequestCancellation() {
        // Static methods only
    }

    /**
     * Has the requests of an HTTP client end when cancelled, those sent through {@link #cancellable(Callable)}.
     *
     * @param httpClient The builder of the HTTP client
     */
    static void addTo(HttpAsyncClientBuilder httpClient) {
        // Called by the thread sending the request
        httpClient.addExecInterceptorFirst("cancellation", (request, entity, scope, chain, callback) -> {
            scope.clientContext.setAttribute(EXCHANGE, CURRENT.get());
            chain.proceed(request, entity, scope, callback);
        });
        // Called once the connection is open, right before the exchange
        httpClient.addExecInterceptorLast("exchange", (request, entity, scope, chain, callback) -> {
            CancellableDependency exchange = (CancellableDependency) scope.clientContext.getAttribute(EXCHANGE);
            chain.proceed(request, entity, scope, callback);
            if (exchange != null) {
                exchange.setDependency(() -> {
                    callback.failed(new CancellationException("The request was cancelled"));
                    return true;
                });
            }
        });
    }

    /**
     * Sends a request, ending it once the future of its answer is cancelled.
     *
     * @param sending Sends the request, through a client given to {@link #addTo(HttpAsyncClientBuilder)}
     * @param <T>     The type of the answer
     * @return The future of the answer
     * @throws Exception If the request cannot be sent
     */
    static <T> CompletableFuture<T> cancellable(Callable<CompletableFuture<T>> sending) throws Exception {
        CancellableDependency exchange = new ComplexCancellable();
        CURRENT.set(exchange);
        try {
            CompletableFuture<T> request = sending.call();
            request.whenComplete((answer, failure) -> {
                if (request.isCancelled()) {
                    exchange.cancel();
                }
            });
            return request;
        } finally {
            CURRENT.remove();
        }
    }

}
