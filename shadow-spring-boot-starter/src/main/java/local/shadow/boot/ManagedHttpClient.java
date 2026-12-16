package local.shadow.boot;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

final class ManagedHttpClient implements AutoCloseable {
    private static final Method SHUTDOWN_NOW = shutdownMethod();

    private final Set<CompletableFuture<?>> pending = new HashSet<>();
    private HttpClient client;

    ManagedHttpClient(HttpClient client) {
        this.client = client;
    }

    synchronized <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                                  HttpResponse.BodyHandler<T> handler) {
        if (client == null) {
            return CompletableFuture.failedFuture(new IOException("Shadow HTTP client closed"));
        }
        var exchange = client.sendAsync(request, handler);
        pending.add(exchange);
        exchange.whenComplete((response, failure) -> forget(exchange));
        return exchange;
    }

    private synchronized void forget(CompletableFuture<?> exchange) {
        pending.remove(exchange);
    }

    <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return await(sendAsync(request, handler));
    }

    static <T> HttpResponse<T> await(CompletableFuture<HttpResponse<T>> exchange)
            throws IOException, InterruptedException {
        try {
            return exchange.get();
        } catch (InterruptedException interrupted) {
            exchange.cancel(true);
            throw interrupted;
        } catch (CancellationException cancelled) {
            throw new IOException("Shadow HTTP exchange cancelled", cancelled);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IllegalStateException("Shadow HTTP dispatch failed", failed.getCause());
        }
    }

    @Override
    public void close() {
        HttpClient closing;
        Set<CompletableFuture<?>> exchanges;
        synchronized (this) {
            // Java 17 releases the selector and idle connections once the client facade is unreachable.
            closing = client;
            client = null;
            exchanges = Set.copyOf(pending);
        }
        exchanges.forEach(exchange -> exchange.cancel(true));
        if (closing != null && SHUTDOWN_NOW != null) {
            try {
                SHUTDOWN_NOW.invoke(closing);
            } catch (ReflectiveOperationException invalid) {
                throw new IllegalStateException("Shadow HTTP client shutdown failed", invalid);
            }
        }
    }

    private static Method shutdownMethod() {
        try {
            return HttpClient.class.getMethod("shutdownNow");
        } catch (NoSuchMethodException unavailable) {
            return null;
        }
    }
}
