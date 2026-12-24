package local.shadow.boot;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import local.shadow.CandidateExecution;
import local.shadow.ExternalReplay;
import local.shadow.RemoteTrace;
import local.shadow.Shadow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import local.shadow.boot.ShadowAutoConfiguration.ShadowMetrics;

final class RemoteTarget implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RemoteTarget.class);
    private static final String NO_DELAY = "sun.net.httpserver.nodelay";

    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final RemoteCredential credential;
    private final int limit;
    private final Map<String, RemoteTargetOperation<?, ?>> operations;
    private final Shadow shadow;
    private final ShadowContract definition;
    private final RemoteTrace.Definition captureDefinition;
    private final ShadowMetrics metrics;
    private final ReplayStore replays;
    private final ExternalHttp externalHttp;
    private final ExternalReplay.Settings externalSettings;
    private final String externalContract;
    private final boolean optimizeHead;
    private final List<String> expectedContract;
    private final List<String> expectedExternalContract;
    private final Map<String, List<String>> expectedOperations;

    RemoteTarget(RemoteProperties properties, ShadowProperties settings, Shadow shadow,
                 List<RemoteTargetOperation<?, ?>> registered, ShadowMetrics metrics, ShadowContract definition,
                 ClassLoader loader, HierarchicalBeanFactory beans, Shadow.StepRecorder recorder, ExternalHttp externalHttp)
            throws IOException {
        var target = properties.requiredTarget();
        credential = target.credential();
        this.shadow = shadow;
        this.metrics = metrics;
        this.definition = definition;
        this.externalHttp = externalHttp;
        externalSettings = shadow.externalReplaySettings() != null && shadow.externalReplaySettings().remoteEnabled()
                ? shadow.externalReplaySettings() : null;
        externalContract = externalSettings == null ? null : externalHttp.remoteIdentity();
        captureDefinition = definition == null ? null
                : definition.definition(RemoteProperties.Role.TARGET, loader, recorder, beans);
        Map<String, RemoteTargetOperation<?, ?>> byName = new HashMap<>();
        for (RemoteTargetOperation<?, ?> operation : registered) {
            if (definition != null) {
                definition.validateRegistration(operation.contract());
            }
            if (byName.putIfAbsent(operation.contract().operation(), operation) != null) {
                throw new IllegalArgumentException("Duplicate REMOTE TARGET operation ID in RemoteTargetOperation beans");
            }
        }
        if (byName.isEmpty()) {
            throw new IllegalArgumentException("REMOTE TARGET requires at least one RemoteTargetOperation bean");
        }
        operations = Map.copyOf(byName);
        optimizeHead = properties.remoteHeadOptimization();
        expectedContract = definition == null ? List.of() : List.of(definition.identity());
        expectedExternalContract = externalContract == null ? List.of() : List.of(externalContract);
        var identities = new HashMap<String, List<String>>();
        if (optimizeHead && externalContract != null) {
            operations.forEach((name, operation) -> identities.put(name, List.of(operation.contract().externalIdentity())));
        }
        expectedOperations = Map.copyOf(identities);
        replays = new ReplayStore(target.replayCapacity(), System::nanoTime);
        if (metrics != null) {
            metrics.bindTargetReplays(replays);
        }
        limit = properties.maxPayloadBytes();
        server = listener(target, settings.queueCapacity());
        executor = new ThreadPoolExecutor(settings.workers(), settings.workers(), 0, TimeUnit.NANOSECONDS,
                new ArrayBlockingQueue<>(settings.queueCapacity()),
                RemoteThreads.factory("shadow-target-"));
        server.setExecutor(executor);
        server.createContext(RemoteWire.PATH, this::handle);
        server.createContext(RemoteWire.EXTERNAL_PATH, this::handle);
        if (properties.remoteConnectionPreparation()) {
            server.createContext(HttpConnectionPreparation.PATH, this::prepareConnection);
        }
        server.start();
        if (optimizeHead && settings.queueCapacity() >= settings.workers()) {
            executor.prestartAllCoreThreads();
        }
    }

    int port() {
        return server.getAddress().getPort();
    }

    private static HttpServer listener(RemoteProperties.Target target, int backlog) throws IOException {
        var address = target.listener();
        sendResponsesWithoutDelay();
        if (!target.tls()) {
            return HttpServer.create(address, backlog);
        }
        try {
            var tls = new HttpsConfigurator(SSLContext.getDefault());
            var server = HttpsServer.create(address, backlog);
            server.setHttpsConfigurator(tls);
            return server;
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Could not initialize REMOTE TARGET TLS");
        }
    }

    /**
     * Before JDK 23, HttpServer sends the headers and the body of a response separately, and on Linux the body can wait
     * about 40 ms for the client to acknowledge the headers (JDK-6968351). There is no setting for a single server. The
     * JDK reads this property once, when the JVM creates its first HttpServer.
     */
    private static void sendResponsesWithoutDelay() {
        if (Runtime.version().feature() < 23 && System.getProperties().putIfAbsent(NO_DELAY, "true") == null) {
            LOG.info("Shadow REMOTE TARGET set {}=true for every JDK HttpServer in this JVM. "
                    + "This has no effect if other code created an HttpServer first. In that case, start the JVM with "
                    + "-D{}=true. To keep the JDK default, start it with -D{}=false.", NO_DELAY, NO_DELAY, NO_DELAY);
        }
    }

    private void prepareConnection(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!HttpConnectionPreparation.PATH.equals(exchange.getRequestURI().getRawPath())
                    || exchange.getRequestURI().getRawQuery() != null) {
                reject(exchange, 404);
                return;
            }
            if (!"HEAD".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "HEAD");
                reject(exchange, 405);
                return;
            }
            if (!authorized(exchange)) {
                reject(exchange, 403);
                return;
            }
            if (!readEmptyHead(exchange)) {
                reject(exchange, 400);
                return;
            }
            exchange.getResponseHeaders().set(HttpConnectionPreparation.HEADER, "1");
            reject(exchange, 204);
        }
    }

    private boolean authorized(HttpExchange exchange) {
        return credential.matches(exchange.getRequestHeaders());
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            boolean externalPath = RemoteWire.EXTERNAL_PATH.equals(path);
            if ((!externalPath && !RemoteWire.PATH.equals(path))
                    || exchange.getRequestURI().getRawQuery() != null) {
                reject(exchange, 404);
                return;
            }
            boolean negotiation = externalPath && "HEAD".equals(exchange.getRequestMethod());
            if (!negotiation && !"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", externalPath ? "HEAD, POST" : "POST");
                reject(exchange, 405);
                return;
            }
            var headers = exchange.getRequestHeaders();
            if (!authorized(exchange)) {
                reject(exchange, 403);
                return;
            }
            if (!RemoteWire.CONTENT_TYPE.equals(headers.getFirst("Content-Type"))) {
                reject(exchange, 415);
                return;
            }
            if (!expectedContract.equals(headers.getOrDefault(ShadowContract.HEADER, List.of()))) {
                reject(exchange, 412);
                return;
            }
            if (externalPath != (externalContract != null)
                    || !expectedExternalContract.equals(headers.getOrDefault(RemoteWire.EXTERNAL_CONTRACT, List.of()))) {
                reject(exchange, 412);
                return;
            }
            String externalOperation = null;
            if (externalPath) {
                List<String> names = headers.getOrDefault(RemoteWire.EXTERNAL_OPERATION, List.of());
                RemoteTargetOperation<?, ?> registered = names.size() == 1 ? operations.get(names.get(0)) : null;
                if (registered == null || !headers.getOrDefault(RemoteWire.EXTERNAL_OPERATION_CONTRACT, List.of())
                        .equals(optimizeHead ? expectedOperations.get(names.get(0)) : List.of(registered.contract().externalIdentity()))) {
                    reject(exchange, 412);
                    return;
                }
                externalOperation = registered.contract().operation();
            }
            if (negotiation) {
                if (!readEmptyHead(exchange)) {
                    reject(exchange, 400);
                    return;
                }
                responseContracts(exchange);
                reject(exchange, 204);
                return;
            }
            String length = headers.getFirst("Content-Length");
            int size;
            try {
                size = length == null ? -1 : Integer.parseInt(length);
            } catch (NumberFormatException invalid) {
                size = -1;
            }
            if (size < 0 || size > limit) {
                reject(exchange, size < 0 ? 411 : 413);
                return;
            }
            RemoteWire.Request request;
            RemoteTargetOperation<?, ?> operation;
            try {
                byte[] body = exchange.getRequestBody().readNBytes(size);
                if (body.length != size) {
                    reject(exchange, 400);
                    return;
                }
                request = RemoteWire.readRequest(body, externalSettings);
                if (externalPath && !request.header().operation().equals(externalOperation)) {
                    reject(exchange, 412);
                    return;
                }
                operation = operations.get(request.header().operation());
                if (operation == null || operation.contract().schemaVersion() != request.header().schemaVersion()) {
                    reject(exchange, 422);
                    return;
                }
                operation.contract().validateFields(request.fields());
                if (request.externalReplay() != null
                        && !request.externalReplay().entries().stream().allMatch(externalHttp::permits)) {
                    reject(exchange, 412);
                    return;
                }
            } catch (IOException | RuntimeException invalid) {
                reject(exchange, 400);
                return;
            }
            UUID id = request.header().id();
            var admission = replays.reserve(id);
            if (admission != ReplayStore.Admission.ACCEPTED) {
                reject(exchange, admission == ReplayStore.Admission.DUPLICATE ? 409 : 503);
                return;
            }
            try (var span = shadow.telemetry().server(headers.get("traceparent"))) {
                byte[] body;
                try {
                    RemoteTrace trace = operation.execute(request.fields(), shadow, captureDefinition, request.externalReplay());
                    if (metrics != null) {
                        if (request.externalReplay() != null && !request.externalReplay().entries().isEmpty()) {
                            metrics.externalReplayCapture();
                        } else {
                            metrics.capture(trace);
                        }
                    }
                    body = RemoteWire.response(request.header(), trace, limit,
                            definition != null && definition.hasBindings(), definition != null && definition.hasBeanBindings());
                } catch (CandidateExecution.Blocked blocked) {
                    span.error();
                    if (metrics != null) {
                        metrics.candidateBlocked(blocked.boundary());
                    }
                    reject(exchange, RemoteWire.CANDIDATE_SIDE_EFFECT_BLOCKED);
                    return;
                } catch (ExternalReplay.Failure failure) {
                    span.error();
                    if (externalContract == null) {
                        reject(exchange, 500);
                        return;
                    }
                    responseContracts(exchange);
                    exchange.getResponseHeaders().set(RemoteWire.EXTERNAL_FAILURE, failure.status().name());
                    reject(exchange, RemoteWire.EXTERNAL_REPLAY_FAILED);
                    return;
                } catch (Exception failed) {
                    span.error();
                    reject(exchange, 500);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", RemoteWire.CONTENT_TYPE);
                responseContracts(exchange);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                replays.complete(id);
            }
        }
    }

    private static boolean readEmptyHead(HttpExchange exchange) throws IOException {
        var headers = exchange.getRequestHeaders();
        if (headers.containsKey("Transfer-Encoding")
                || !headers.getOrDefault("Content-Length", List.of("0")).equals(List.of("0"))) {
            return false;
        }
        // Older JDK HTTP servers close a HEAD connection unless the request stream reached EOF.
        return exchange.getRequestBody().read() == -1;
    }

    private void responseContracts(HttpExchange exchange) {
        if (definition != null) {
            exchange.getResponseHeaders().set(ShadowContract.HEADER, definition.identity());
        }
        if (externalContract != null) {
            exchange.getResponseHeaders().set(RemoteWire.EXTERNAL_CONTRACT, externalContract);
        }
    }

    private static void reject(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
