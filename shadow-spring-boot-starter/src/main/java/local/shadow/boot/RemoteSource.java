package local.shadow.boot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Function;
import local.shadow.ExternalReplay;
import local.shadow.RemoteTrace;
import local.shadow.RemoteTrace.Reply;
import local.shadow.Report.Status;
import local.shadow.Shadow;
import local.shadow.boot.ShadowAutoConfiguration.ShadowMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;

public final class RemoteSource implements AutoCloseable, SmartInitializingSingleton {
    private static final Logger LOG = LoggerFactory.getLogger(RemoteSource.class);

    private final ManagedHttpClient client;
    private final boolean prepareConnection;
    private final int preparationConnections;
    private final Duration preparationTimeout;
    private final HttpConnectionPreparation preparation = new HttpConnectionPreparation();
    private volatile boolean closed;
    private final ThreadPoolExecutor httpIo;
    private final URI url;
    private final RemoteCredential credential;
    private final boolean optimizeHead;
    private final boolean asyncHttp;
    private final List<String> expectedContract;
    private final List<String> expectedExternalContract;
    private final HttpResponse.BodyHandler<byte[]> boundedBody;
    private final int limit;
    private final Shadow shadow;
    private final ShadowProperties settings;
    private final ShadowContract definition;
    private final RemoteTrace.Definition captureDefinition;
    private final RemoteCircuitBreaker.Settings breakerSettings;
    private final ShadowMetrics metrics;
    private final String externalContract;
    private final ExternalHttp externalHttp;
    private record Prepared(HttpRequest.Builder message, HttpRequest preflight, RemoteWire.Header header, Reply rejected) {
        Prepared(Status rejected) {
            this(null, null, null, new Reply(null, rejected, null));
        }
    }

    private final Set<String> registrations = ConcurrentHashMap.newKeySet();

    RemoteSource(RemoteProperties properties, ShadowProperties settings, Shadow shadow, ShadowContract definition,
                 ClassLoader loader, HierarchicalBeanFactory beans, Shadow.StepRecorder recorder,
                 RemoteCircuitBreaker.Settings breakerSettings, ShadowMetrics metrics, ExternalHttp externalHttp) {
        this.breakerSettings = breakerSettings;
        this.metrics = metrics;
        captureDefinition = definition == null ? null
                : definition.definition(RemoteProperties.Role.SOURCE, loader, recorder, beans);
        RemoteProperties.Target target = properties.requiredTarget();
        URI configuredUrl = target.sourceUrl();
        boolean external = shadow.externalReplaySettings() != null && shadow.externalReplaySettings().remoteEnabled();
        this.externalHttp = externalHttp;
        externalContract = external ? externalHttp.remoteIdentity() : null;
        url = external ? configuredUrl.resolve(RemoteWire.EXTERNAL_PATH) : configuredUrl;
        credential = target.credential();
        asyncHttp = properties.remoteAsyncHttp();
        prepareConnection = properties.remoteConnectionPreparation();
        preparationConnections = properties.remotePreparationConnections();
        preparationTimeout = properties.remotePreparationTimeout() == null
                ? HttpConnectionPreparation.defaultBudget(settings.timeout()) : properties.remotePreparationTimeout();
        httpIo = asyncHttp ? executor(Math.min(settings.workers(), 2), Math.max(settings.workers(), settings.queueCapacity()),
                "shadow-remote-io-") : null;
        var http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(settings.timeout());
        if (httpIo != null) {
            // HttpClient stops its selector when the I/O executor rejects a task.
            httpIo.setRejectedExecutionHandler((task, executor) -> {
                if (executor.isShutdown()) {
                    throw new RejectedExecutionException("Remote HTTP I/O executor closed");
                }
                task.run();
            });
            http.executor(httpIo);
        }
        client = new ManagedHttpClient(http.build());
        this.settings = settings;
        this.shadow = shadow;
        this.definition = definition;
        limit = properties.maxPayloadBytes();
        optimizeHead = properties.remoteHeadOptimization();
        expectedContract = definition == null ? List.of() : List.of(definition.identity());
        expectedExternalContract = externalContract == null ? List.of() : List.of(externalContract);
        boundedBody = ignored -> new BoundedBody(limit);
    }

    private static ThreadPoolExecutor executor(int workers, int capacity, String prefix) {
        return new ThreadPoolExecutor(workers, workers, 0, TimeUnit.NANOSECONDS, new ArrayBlockingQueue<>(capacity),
                RemoteThreads.factory(prefix),
                new ThreadPoolExecutor.AbortPolicy());
    }

    @FunctionalInterface
    public interface Calculation<I, O, E extends Exception> {
        O compare(I immutableInput) throws E;
    }

    public <I, O, E extends Exception> Calculation<I, O, E> register(
            RemoteContract contract, Function<I, Map<String, Long>> fields, Shadow.Operation<I, O, E> baseline) {
        return registerOperation(contract, fields, null, baseline);
    }

    public <I, O, E extends Exception> Calculation<I, O, E> register(
            RemoteContract contract, Function<I, Map<String, Long>> fields, Function<I, Shadow.Sampling> sampling,
            Shadow.Operation<I, O, E> baseline) {
        return registerOperation(contract, fields, Objects.requireNonNull(sampling), baseline);
    }

    private <I, O, E extends Exception> Calculation<I, O, E> registerOperation(
            RemoteContract contract, Function<I, Map<String, Long>> fields, Function<I, Shadow.Sampling> sampling,
            Shadow.Operation<I, O, E> baseline) {
        Objects.requireNonNull(fields);
        Objects.requireNonNull(baseline);
        if (definition != null) {
            definition.validateRegistration(contract);
        }
        if (!registrations.add(contract.operation())) {
            throw new IllegalArgumentException("Duplicate REMOTE SOURCE operation ID; register each operation once");
        }
        RemoteTrace.Projection projection = contract.projection();
        var breaker = breakerSettings.enabled() ? new RemoteCircuitBreaker(breakerSettings, System::nanoTime) : null;
        var attempts = new LongAdder();
        if (metrics != null) {
            metrics.bindRemoteAttempts(contract.operation(), attempts);
            if (breaker != null) {
                metrics.bindRemoteCircuit(contract.operation(), breaker);
            }
        }
        HttpRequest template = optimizeHead && externalContract != null
                ? requestBuilder(contract).method("HEAD", HttpRequest.BodyPublishers.noBody()).build() : null;
        if (asyncHttp) {
            RemoteTrace.AsyncDispatch<I> transport = (id, input, transmission, completion) ->
                    runExchange(prepare(id, contract, fields.apply(input), transmission, template),
                            contract, transmission, attempts, completion);
            return input -> shadow.compareRemoteDispatched(contract.operation(), input,
                    sampling == null ? null : samplingFor(input, sampling), baseline,
                    transport, projection, captureDefinition, breaker);
        }
        RemoteTrace.TransportExchange<I> transport = (id, input, transmission) ->
                exchange(prepare(id, contract, fields.apply(input), transmission, template), contract,
                        breaker != null || externalContract != null ? transmission : null, attempts);
        return input -> shadow.compareRemote(contract.operation(), input,
                sampling == null ? null : samplingFor(input, sampling), baseline, transport,
                projection, captureDefinition, breaker);
    }

    private static <I> Shadow.Sampling samplingFor(I input, Function<I, Shadow.Sampling> sampling) {
        try {
            return sampling.apply(input);
        } catch (RuntimeException | LinkageError | AssertionError invalidPolicy) {
            return new Shadow.Sampling(Double.NaN);
        }
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (definition != null && registrations.isEmpty()) {
            throw new IllegalArgumentException("Register the shadow contract operation at startup");
        }
        if (asyncHttp && !registrations.isEmpty() && settings.sampleRate() > 0) {
            httpIo.prestartAllCoreThreads();
            shadow.prestartRemoteWorkers();
        }
        if (prepareConnection && !registrations.isEmpty() && settings.sampleRate() > 0) {
            preparation.start(client, url, preparationTimeout, preparationConnections, credential);
        }
    }

    public HttpConnectionPreparation.Result connectionPreparation() {
        return preparation.result();
    }

    private Prepared prepare(UUID id, RemoteContract contract, Map<String, Long> fields,
                             RemoteTrace.Transmission transmission, HttpRequest template) {
        var header = new RemoteWire.Header(contract, id);
        byte[] request;
        ExternalReplay.Payload replay = externalContract == null ? null : transmission.externalReplay();
        if (externalContract != null && replay == null) {
            return new Prepared(Status.REPLAY_EXPIRED);
        }
        if (replay != null && !replay.entries().stream().allMatch(externalHttp::permits)) {
            return new Prepared(Status.REPLAY_CONTRACT_MISMATCH);
        }
        try {
            Map<String, Long> allowed = Map.copyOf(fields);
            contract.validateFields(allowed);
            request = RemoteWire.request(header, allowed, limit, replay);
        } catch (RemoteWire.PayloadTooLarge tooLarge) {
            return new Prepared(replay == null ? Status.REMOTE_PROTOCOL_FAILED : Status.REPLAY_LIMIT_EXCEEDED);
        } catch (IOException | RuntimeException invalid) {
            return new Prepared(Status.REMOTE_PROTOCOL_FAILED);
        }
        HttpRequest.Builder message = template == null ? requestBuilder(contract) : HttpRequest.newBuilder(template, (name, value) -> true);
        HttpRequest preflight = template != null ? template : externalContract == null ? null
                : message.copy().method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
        message.POST(HttpRequest.BodyPublishers.ofByteArray(request));
        return new Prepared(message, preflight, header, null);
    }

    private HttpRequest.Builder requestBuilder(RemoteContract contract) {
        HttpRequest.Builder message = HttpRequest.newBuilder(url).timeout(settings.timeout())
                .header("Content-Type", RemoteWire.CONTENT_TYPE);
        credential.apply(message);
        if (definition != null) {
            message.header(ShadowContract.HEADER, definition.identity());
        }
        if (externalContract != null) {
            message.header(RemoteWire.EXTERNAL_CONTRACT, externalContract)
                    .header(RemoteWire.EXTERNAL_OPERATION, contract.operation())
                    .header(RemoteWire.EXTERNAL_OPERATION_CONTRACT, contract.externalIdentity());
        }
        return message;
    }

    private Reply exchange(Prepared prepared, RemoteContract contract, RemoteTrace.Transmission transmission,
                           LongAdder attempts) throws InterruptedException {
        if (prepared.rejected() != null) {
            return prepared.rejected();
        }
        var telemetry = shadow.telemetry();
        if (!telemetry.enabled()) {
            return send(prepared, contract, transmission, attempts);
        }
        try (var span = telemetry.client()) {
            span.injectTraceparent(value -> prepared.message().header("traceparent", value));
            try {
                Reply reply = send(prepared, contract, transmission, attempts);
                if (reply.failure() != null) {
                    span.error();
                }
                return reply;
            } catch (InterruptedException | RuntimeException | Error failure) {
                span.error();
                throw failure;
            }
        }
    }

    private Reply send(Prepared prepared, RemoteContract contract, RemoteTrace.Transmission transmission,
                       LongAdder attempts) throws InterruptedException {
        long start = System.nanoTime();
        try {
            if (prepared.preflight() != null) {
                Reply rejected = rejectedConsent(sendRequest(prepared.preflight(), transmission, null), start);
                if (rejected != null) {
                    return rejected;
                }
            }
            return decode(sendRequest(prepared.message().build(), transmission, attempts),
                    prepared.header(), contract, start);
        } catch (IOException failed) {
            return closed ? new Reply(null, Status.CLOSED, null) : transportFailure(failed, start);
        }
    }

    private void runExchange(Prepared prepared, RemoteContract contract, RemoteTrace.Transmission transmission,
                             LongAdder attempts, BiConsumer<Reply, Throwable> completion) {
        if (closed) {
            completion.accept(new Reply(null, Status.CLOSED, null), null);
            return;
        }
        // The candidate worker owns this exchange. HttpClient has dedicated I/O workers.
        Reply reply;
        try {
            reply = exchange(prepared, contract, transmission, attempts);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (closed) {
                completion.accept(new Reply(null, Status.CLOSED, null), null);
            } else {
                completion.accept(null, interrupted);
            }
            return;
        } catch (Throwable failure) {
            if (closed) {
                completion.accept(new Reply(null, Status.CLOSED, null), null);
            } else {
                completion.accept(null, failure);
            }
            return;
        }
        completion.accept(closed ? new Reply(null, Status.CLOSED, null) : reply, null);
    }

    private Reply rejectedConsent(HttpResponse<?> consent, long start) {
        if (consent == null) {
            return new Reply(null, Status.CLOSED, null);
        }
        if (consent.statusCode() == 204 && contractHeadersMatch(consent)) {
            return null;
        }
        Status status = switch (consent.statusCode()) {
            case 401, 403 -> Status.REMOTE_AUTHENTICATION_FAILED;
            case 412 -> Status.REMOTE_CONTRACT_MISMATCH;
            default -> Status.REPLAY_CONTRACT_MISMATCH;
        };
        return new Reply(null, status, System.nanoTime() - start);
    }

    private Reply transportFailure(Throwable failed, long start) {
        Status status;
        if (failed instanceof HttpTimeoutException) {
            status = Status.TIMED_OUT;
        } else if (failed instanceof PayloadTooLarge || failed.getCause() instanceof PayloadTooLarge) {
            status = Status.REMOTE_PROTOCOL_FAILED;
        } else {
            status = Status.REMOTE_TRANSPORT_FAILED;
        }
        return new Reply(null, status, System.nanoTime() - start);
    }

    private Reply decode(HttpResponse<byte[]> response, RemoteWire.Header header, RemoteContract contract, long start) {
        if (response == null) {
            return new Reply(null, Status.CLOSED, null);
        }
        long nanos = System.nanoTime() - start;
        if (response.statusCode() != 200) {
            Status status = switch (response.statusCode()) {
                case RemoteWire.CANDIDATE_SIDE_EFFECT_BLOCKED -> Status.CANDIDATE_SIDE_EFFECT_BLOCKED;
                case RemoteWire.EXTERNAL_REPLAY_FAILED -> replayFailure(response);
                case 404 -> externalContract == null ? Status.REMOTE_PROTOCOL_FAILED : Status.REPLAY_CONTRACT_MISMATCH;
                case 500 -> Status.CANDIDATE_FAILED;
                case 503 -> Status.REMOTE_TRANSPORT_FAILED;
                case 412 -> Status.REMOTE_CONTRACT_MISMATCH;
                case 401, 403 -> Status.REMOTE_AUTHENTICATION_FAILED;
                default -> Status.REMOTE_PROTOCOL_FAILED;
            };
            return new Reply(null, status, nanos);
        }
        if (!contractHeadersMatch(response)) {
            return new Reply(null, Status.REMOTE_CONTRACT_MISMATCH, nanos);
        }
        try {
            if (!response.headers().firstValue("Content-Type").orElse("").equals(RemoteWire.CONTENT_TYPE)) {
                return new Reply(null, Status.REMOTE_PROTOCOL_FAILED, nanos);
            }
            RemoteTrace trace = RemoteWire.readResponse(response.body(), header, contract, settings.maxMeasuredSteps(),
                    definition != null && definition.hasBindings(), definition != null && definition.hasBeanBindings());
            return new Reply(trace, null, nanos);
        } catch (IOException | RuntimeException invalid) {
            return new Reply(null, Status.REMOTE_PROTOCOL_FAILED, nanos);
        }
    }

    private boolean contractHeadersMatch(HttpResponse<?> response) {
        return expectedExternalContract.equals(response.headers().allValues(RemoteWire.EXTERNAL_CONTRACT))
                && expectedContract.equals(response.headers().allValues(ShadowContract.HEADER));
    }

    private Status replayFailure(HttpResponse<?> response) {
        if (externalContract != null && contractHeadersMatch(response)) {
            var reason = response.headers().allValues(RemoteWire.EXTERNAL_FAILURE);
            if (reason.size() == 1 && reason.get(0).startsWith("REPLAY_")) {
                try {
                    return Status.valueOf(reason.get(0));
                } catch (IllegalArgumentException invalid) {
                    return Status.REMOTE_PROTOCOL_FAILED;
                }
            }
        }
        return Status.REMOTE_PROTOCOL_FAILED;
    }

    private HttpResponse<byte[]> sendRequest(HttpRequest request, RemoteTrace.Transmission transmission,
                                             LongAdder attempts) throws IOException, InterruptedException {
        var handler = bodyHandler(request);
        if (!LOG.isDebugEnabled()) {
            return dispatch(request, handler, transmission, attempts);
        }
        var status = new AtomicInteger();
        try {
            var response = dispatch(request, info -> {
                status.set(info.statusCode());
                return handler.apply(info);
            }, transmission, attempts);
            if (response != null && response.statusCode() != ("HEAD".equals(request.method()) ? 204 : 200)) {
                LOG.debug("Shadow remote HTTP failure stage={} status={}", request.method(), response.statusCode());
            }
            return response;
        } catch (IOException | InterruptedException | RuntimeException failure) {
            Throwable cause = failure.getCause();
            LOG.debug("Shadow remote HTTP failure stage={} status={} exception={} cause={}", request.method(),
                    status.get() == 0 ? "unavailable" : status.get(), failure.getClass().getName(),
                    cause == null ? "unavailable" : cause.getClass().getName());
            throw failure;
        }
    }

    private HttpResponse<byte[]> dispatch(HttpRequest request, HttpResponse.BodyHandler<byte[]> handler,
                                          RemoteTrace.Transmission transmission, LongAdder attempts)
            throws IOException, InterruptedException {
        if (transmission == null) {
            if (attempts != null) {
                attempts.increment();
            }
            return client.send(request, handler);
        }
        if (asyncHttp) {
            // Keep the admission gate free while the dedicated worker waits for the response.
            if (transmission.begin(() -> {
                if (attempts != null) {
                    attempts.increment();
                }
                return Boolean.TRUE;
            }) == null) {
                return null;
            }
            return client.send(request, handler);
        }
        var sent = transmission.begin(() -> {
            if (attempts != null) {
                attempts.increment();
            }
            return client.sendAsync(request, handler);
        });
        if (sent == null) {
            return null;
        }
        return ManagedHttpClient.await(sent);
    }

    private HttpResponse.BodyHandler<byte[]> bodyHandler(HttpRequest request) {
        return optimizeHead && "HEAD".equals(request.method())
                ? ignored -> HttpResponse.BodySubscribers.replacing(null) : boundedBody;
    }

    @Override
    public void close() {
        closed = true;
        preparation.close();
        try {
            client.close();
        } finally {
            if (httpIo != null) {
                httpIo.shutdownNow();
            }
        }
    }

    private static final class PayloadTooLarge extends IOException {
        PayloadTooLarge() {
            super("Remote response exceeds limit");
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Subscription subscription;

        BoundedBody(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > limit - bytes.size()) {
                    result.completeExceptionally(new PayloadTooLarge());
                    subscription.cancel();
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
