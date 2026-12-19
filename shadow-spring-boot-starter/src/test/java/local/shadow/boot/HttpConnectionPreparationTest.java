package local.shadow.boot;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static local.shadow.boot.HttpConnectionPreparation.Status.*;
import static org.assertj.core.api.Assertions.assertThat;

class HttpConnectionPreparationTest {
    @Test
    void preparesABoundedBatchOfDistinctConnectionsAtTheExplicitOrigin() throws Exception {
        var requests = new CountDownLatch(4);
        var ports = ConcurrentHashMap.<Integer>newKeySet();
        var businessPorts = ConcurrentHashMap.<Integer>newKeySet();
        var invalid = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(command -> RemoteThreads.daemon("test-http", command).start());
        server.createContext(HttpConnectionPreparation.PATH, exchange -> {
            try (exchange) {
                ports.add(exchange.getRemoteAddress().getPort());
                if (!"HEAD".equals(exchange.getRequestMethod()) || exchange.getRequestURI().getRawQuery() != null
                        || exchange.getRequestHeaders().getFirst("Authorization") != null
                        || exchange.getRequestBody().read() != -1) {
                    invalid.incrementAndGet();
                }
                requests.countDown();
                try {
                    if (requests.await(900, TimeUnit.MILLISECONDS)) {
                        exchange.getResponseHeaders().set(HttpConnectionPreparation.HEADER, "1");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.createContext("/quote", exchange -> {
            try (exchange) {
                businessPorts.add(exchange.getRemoteAddress().getPort());
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        try (var external = external(server, Duration.ofSeconds(2))) {
            var quote = external.endpoint("quote");
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> quote.prepareConnections(HttpConnectionPreparation.MAX_CONNECTIONS + 1));
            assertThat(quote.prepareConnections(4)).isTrue();
            assertThat(quote.prepareConnections(4)).isFalse();
            await(external);
            assertThat(external.connectionPreparation().status()).isEqualTo(SUCCEEDED);
            assertThat(external.connectionPreparation().attempts()).isEqualTo(4);
            assertThat(ports).hasSize(4);
            assertThat(businessPorts).isEmpty();
            assertThat(invalid.get()).isZero();
            assertThat(quote.send("key", "quote", "GET", "/quote", Map.of(), new byte[0]).statusCode()).isEqualTo(200);
            assertThat(ports).containsAll(Set.copyOf(businessPorts));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preparesOnlyExplicitOriginAndReusesTheConnectionWithoutBusinessHeaders() throws Exception {
        var prepPort = new AtomicInteger();
        var businessPort = new AtomicInteger();
        var requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(HttpConnectionPreparation.PATH, exchange -> {
            try (exchange) {
                prepPort.set(exchange.getRemoteAddress().getPort());
                if ("HEAD".equals(exchange.getRequestMethod()) && exchange.getRequestURI().getRawQuery() == null
                        && exchange.getRequestHeaders().getFirst("Authorization") == null
                        && exchange.getRequestBody().read() == -1) {
                    exchange.getResponseHeaders().set(HttpConnectionPreparation.HEADER, "1");
                }
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.createContext("/quote", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                businessPort.set(exchange.getRemoteAddress().getPort());
                exchange.sendResponseHeaders("Bearer order".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        ? 200 : 403, -1);
            }
        });
        server.start();
        try (var external = external(server, Duration.ofSeconds(2))) {
            var quote = external.endpoint("quote");
            assertThat(external.connectionPreparation().status()).isEqualTo(NOT_REQUESTED);
            assertThat(prepPort.get()).isZero();
            assertThat(quote.prepareConnection()).isTrue();
            assertThat(quote.prepareConnection()).isFalse();
            await(external);
            assertThat(external.connectionPreparation().status()).isEqualTo(SUCCEEDED);
            assertThat(external.connectionPreparation().attempts()).isEqualTo(1);
            assertThat(requests.get()).isZero();
            assertThat(quote.send("key", "quote", "GET", "/quote",
                    Map.of("Authorization", "Bearer order"), new byte[0]).statusCode()).isEqualTo(200);
            assertThat(businessPort.get()).isPositive().isEqualTo(prepPort.get());
            assertThat(requests.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {307, 403})
    void incompatibleOrTimedOutPreparationDoesNotGateOriginalRequests(int responseStatus) throws Exception {
        var delayed = new CountDownLatch(1);
        var calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(command -> RemoteThreads.daemon("test-http", command).start());
        server.createContext(HttpConnectionPreparation.PATH, exchange -> {
            try (exchange) {
                if (calls.incrementAndGet() > 1) {
                    try {
                        delayed.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                exchange.getResponseHeaders().set("Location", "/quote");
                exchange.sendResponseHeaders(responseStatus, -1);
            }
        });
        var requests = new AtomicInteger();
        server.createContext("/quote", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        try (var old = external(server, Duration.ofSeconds(2));
             var slow = external(server, Duration.ofMillis(500))) {
            old.endpoint("quote").prepareConnection();
            await(old);
            assertThat(old.connectionPreparation().status()).isEqualTo(INCOMPATIBLE);
            assertThat(requests.get()).isZero();
            var quote = slow.endpoint("quote");
            quote.prepareConnection();
            await(slow);
            assertThat(slow.connectionPreparation().status()).isEqualTo(TIMED_OUT);
            assertThat(quote.send("key", "quote", "GET", "/quote", Map.of(), new byte[0]).statusCode()).isEqualTo(200);
            assertThat(requests.get()).isEqualTo(1);
            slow.close();
            assertThat(slow.connectionPreparation().status()).isEqualTo(CLOSED);
            assertThat(quote.prepareConnection()).isFalse();
        } finally {
            delayed.countDown();
            server.stop(0);
        }
    }

    private static ExternalHttp external(HttpServer server, Duration timeout) {
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        return new ExternalHttp(null, java.util.List.of(
                new ExternalHttp.Registration("quote", origin, timeout, 0, 100, false)));
    }

    private static void await(ExternalHttp client) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (client.connectionPreparation().status() == RUNNING && System.nanoTime() < end) {
            Thread.sleep(5);
        }
    }
}
