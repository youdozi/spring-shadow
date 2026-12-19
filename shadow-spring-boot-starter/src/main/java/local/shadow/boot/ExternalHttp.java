package local.shadow.boot;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import javax.net.ssl.SSLSession;

import local.shadow.CandidateExecution;
import local.shadow.ExternalReplay;
import local.shadow.ExternalReplay.ResponseSnapshot;
import local.shadow.Report.Status;

import static local.shadow.ExternalReplay.utf8;

public final class ExternalHttp implements AutoCloseable {
    private static final String JSON = "application/json";
    private static final Set<String> TRANSPORT_HEADERS = Set.of("content-length", "content-type", "date");
    private static final Set<String> REMOTE_REQUEST_HEADERS = Set.of("accept", "content-type");
    private static final HttpHeaders REPLAY_HEADERS = HttpHeaders.of(Map.of("Content-Type", List.of(JSON)), (k, v) -> true);

    private final ExternalReplay.Settings settings;
    private final Map<String, Registration> registrations;
    private final ManagedHttpClient client;
    private final HttpConnectionPreparation preparation = new HttpConnectionPreparation();

    public record Registration(String id, URI origin, Duration timeout, long minResponse, long maxResponse,
                               boolean remoteAllowed, ExternalJsonSchema responseSchema) {
        public Registration(String id, URI origin, Duration timeout, long minResponse, long maxResponse,
                            boolean remoteAllowed) {
            this(id, origin, timeout, minResponse, maxResponse, remoteAllowed, null);
        }

        public Registration(String id, URI origin, Duration timeout, ExternalJsonSchema responseSchema,
                            boolean remoteAllowed) {
            this(id, origin, timeout, 0, 0, remoteAllowed, java.util.Objects.requireNonNull(responseSchema));
        }

        public Registration {
            if (id == null || !id.matches("[a-z][a-z0-9-]{0,47}") || origin == null || origin.getHost() == null
                    || (!"http".equals(origin.getScheme()) && !"https".equals(origin.getScheme())) || origin.getRawUserInfo() != null
                    || !origin.getRawPath().isEmpty() || origin.getRawQuery() != null || origin.getRawFragment() != null
                    || origin.getPort() == 0 || origin.getPort() > 65535
                    || timeout == null || timeout.isZero() || timeout.isNegative() || minResponse > maxResponse
                    || (responseSchema != null && (minResponse != 0 || maxResponse != 0))
                    || (remoteAllowed && (!"http".equals(origin.getScheme()) || !"127.0.0.1".equals(origin.getHost())
                    || origin.getPort() < 1))) {
                throw new IllegalArgumentException("Invalid external HTTP registration");
            }
        }

        boolean accepts(long value) {
            return value >= minResponse && value <= maxResponse;
        }

        boolean accepts(ResponseSnapshot snapshot) {
            return responseSchema == null ? !snapshot.object() && accepts(snapshot.values().get(0))
                    : responseSchema.accepts(snapshot);
        }

        String responseIdentity() {
            return responseSchema == null ? minResponse + "\n" + maxResponse + "\n" : responseSchema.identity();
        }
    }

    ExternalHttp(ExternalReplay.Settings settings, List<Registration> registered) {
        this.settings = settings;
        Map<String, Registration> byId = new TreeMap<>();
        for (Registration registration : registered) {
            if (byId.putIfAbsent(registration.id(), registration) != null) {
                throw new IllegalArgumentException("Duplicate external HTTP registration");
            }
        }
        this.registrations = Map.copyOf(byId);
        client = registered.isEmpty() ? null : new ManagedHttpClient(HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build());
    }

    public Endpoint endpoint(String id) {
        Registration registration = registrations.get(id);
        if (registration == null) {
            throw new IllegalArgumentException("Unknown external HTTP registration");
        }
        return new Endpoint(registration);
    }

    String remoteIdentity() {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(utf8("external-http-v1\n" + settings.maxRecords() + "\n" + settings.maxBytes() + "\n"
                    + settings.maxRecordingAge().toNanos() + "\n"));
            registrations.values().stream().filter(Registration::remoteAllowed)
                    .sorted(java.util.Comparator.comparing(Registration::id))
                    .forEach(rule -> digest.update(utf8(rule.id() + "\n" + rule.origin().toASCIIString() + "\n"
                            + rule.responseIdentity())));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("External replay contract digest unavailable", impossible);
        }
    }

    boolean permits(ExternalReplay.Entry entry) {
        Registration rule = registrations.get(entry.registration());
        return rule != null && rule.remoteAllowed() && rule.accepts(entry.response());
    }

    public final class Endpoint {
        private final Registration registration;

        private Endpoint(Registration registration) {
            this.registration = registration;
        }

        public boolean prepareConnection() {
            return prepareConnections(1);
        }

        public boolean prepareConnections(int connections) {
            if (CandidateExecution.currentMode() != null) {
                CandidateExecution.check(CandidateExecution.Boundary.HTTP);
                return false;
            }
            return preparation.start(client, registration.origin(),
                    HttpConnectionPreparation.defaultBudget(registration.timeout()), connections, null);
        }

        public HttpResponse<byte[]> send(String businessKey, String repeatKey, String method, String pathAndQuery,
                                         Map<String, String> headers, byte[] body) throws IOException, InterruptedException {
            boolean candidate = CandidateExecution.currentMode() != null;
            if (candidate && settings == null) {
                CandidateExecution.check(CandidateExecution.Boundary.HTTP);
            }
            var tape = settings == null || candidate ? null : ExternalReplay.recording();
            byte[] requestBody;
            HttpRequest request;
            try {
                URI relative = URI.create(pathAndQuery);
                if (!pathAndQuery.startsWith("/") || pathAndQuery.startsWith("//") || relative.isAbsolute()
                        || relative.getRawAuthority() != null || relative.getRawFragment() != null) {
                    throw new IllegalArgumentException("Expected external HTTP path and query");
                }
                requestBody = body.clone();
                var builder = HttpRequest.newBuilder(URI.create(registration.origin().toASCIIString() + relative.toASCIIString()))
                        .timeout(registration.timeout())
                        .method(method, requestBody.length == 0 ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofByteArray(requestBody));
                headers.forEach(builder::header);
                request = builder.build();
            } catch (RuntimeException invalid) {
                if (candidate && settings != null) {
                    throw CandidateExecution.replayFailure(Status.REPLAY_REQUEST_CHANGED);
                }
                if (tape != null) {
                    tape.reject(Status.REPLAY_SOURCE_CALL_FAILED);
                }
                throw invalid;
            }
            if (candidate && settings != null) {
                return replay(request, requestBody, businessKey, repeatKey);
            }
            HttpResponse<byte[]> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            } catch (IOException | InterruptedException | RuntimeException failure) {
                if (tape != null) {
                    tape.reject(Status.REPLAY_SOURCE_CALL_FAILED);
                }
                throw failure;
            }
            if (tape != null) {
                record(tape, request, requestBody, businessKey, repeatKey, response);
            }
            return response;
        }

        private HttpResponse<byte[]> replay(HttpRequest request, byte[] body, String businessKey, String repeatKey) {
            var tape = ExternalReplay.playing();
            if (CandidateExecution.currentMode() == CandidateExecution.Mode.REMOTE_TARGET && !permitsRemote(request)) {
                throw CandidateExecution.replayFailure(Status.REPLAY_CONTRACT_MISMATCH);
            }
            ExternalReplay.Digest key;
            try {
                key = tape.key(registration.id(), businessKey, repeatKey);
            } catch (ExternalReplay.Failure failure) {
                throw CandidateExecution.replayFailure(failure.status());
            }
            var snapshot = tape.consumeSnapshot(registration.id(), key, fingerprint(tape, request, body));
            byte[] response;
            try {
                if (registration.responseSchema() != null) {
                    response = registration.responseSchema().encode(snapshot);
                } else if (registration.accepts(snapshot)) {
                    response = utf8(Long.toString(snapshot.values().get(0)));
                } else {
                    throw CandidateExecution.replayFailure(Status.REPLAY_CONTRACT_MISMATCH);
                }
            } catch (IllegalArgumentException invalid) {
                throw CandidateExecution.replayFailure(Status.REPLAY_CONTRACT_MISMATCH);
            }
            return new ReplayedResponse(request, response);
        }

        private void record(ExternalReplay.Tape tape, HttpRequest request, byte[] body, String businessKey,
                            String repeatKey, HttpResponse<byte[]> response) {
            if (settings.remoteEnabled() && !permitsRemote(request)) {
                tape.reject(Status.REPLAY_CONTRACT_MISMATCH);
                return;
            }
            try {
                var key = tape.key(registration.id(), businessKey, repeatKey);
                var snapshot = supportedResponse(response);
                tape.add(new ExternalReplay.Entry(registration.id(), key, fingerprint(tape, request, body), snapshot));
            } catch (ExternalReplay.Failure failure) {
                tape.reject(failure.status());
            } catch (RuntimeException unsupported) {
                tape.reject(Status.REPLAY_UNSUPPORTED_RESPONSE);
            }
        }

        private boolean permitsRemote(HttpRequest request) {
            return registration.remoteAllowed() && REMOTE_REQUEST_HEADERS.containsAll(request.headers().map().keySet()
                    .stream().map(name -> name.toLowerCase(Locale.ROOT)).toList());
        }

        private ResponseSnapshot supportedResponse(HttpResponse<byte[]> response) {
            byte[] body = response.body();
            var contentTypes = response.headers().allValues("Content-Type");
            var schema = registration.responseSchema();
            boolean json = schema == null ? contentTypes.equals(List.of(JSON)) : contentTypes.size() == 1
                    && contentTypes.get(0).matches("(?i)application/json(?:;[ \t]*charset[ \t]*=[ \t]*(?:utf-8|\"utf-8\"))?");
            if (response.statusCode() != 200 || !json
                    || !TRANSPORT_HEADERS.containsAll(response.headers().map().keySet().stream()
                    .map(name -> name.toLowerCase(Locale.ROOT)).toList())) {
                throw new IllegalArgumentException("Unsupported external HTTP response");
            }
            if (schema != null) {
                return schema.decode(body);
            }
            if (body.length > 20) {
                throw new IllegalArgumentException("Unsupported external HTTP value");
            }
            long value = Long.parseLong(new String(body, StandardCharsets.US_ASCII));
            if (!registration.accepts(value) || !Arrays.equals(body, utf8(Long.toString(value)))) {
                throw new IllegalArgumentException("Unsupported external HTTP value");
            }
            return new ResponseSnapshot(0, List.of(value));
        }
    }

    private static ExternalReplay.Digest fingerprint(ExternalReplay.Tape tape, HttpRequest request, byte[] body) {
        var parts = new ArrayList<byte[]>();
        parts.add(utf8(request.method()));
        parts.add(utf8(request.uri().toASCIIString()));
        parts.add(body);
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(request.headers().map());
        headers.forEach((name, values) -> {
            parts.add(utf8(name.toLowerCase(Locale.ROOT)));
            parts.add(utf8(Integer.toString(values.size())));
            values.forEach(value -> parts.add(utf8(value)));
        });
        return tape.digest("http-request", parts.toArray(byte[][]::new));
    }

    private record ReplayedResponse(HttpRequest request, byte[] encoded) implements HttpResponse<byte[]> {
        @Override public int statusCode() { return 200; }
        @Override public HttpHeaders headers() { return REPLAY_HEADERS; }
        @Override public byte[] body() { return encoded.clone(); }
        @Override public URI uri() { return request.uri(); }
        @Override public Optional<HttpResponse<byte[]>> previousResponse() { return Optional.empty(); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    public HttpConnectionPreparation.Result connectionPreparation() {
        return preparation.result();
    }

    @Override
    public void close() {
        preparation.close();
        if (client != null) {
            client.close();
        }
    }
}
