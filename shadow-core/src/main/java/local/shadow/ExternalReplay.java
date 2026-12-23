package local.shadow;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import local.shadow.Report.Status;

@Internal
public final class ExternalReplay {
    private static final ThreadLocal<Tape> RECORDING = new ThreadLocal<>();
    private static final ThreadLocal<Tape> PLAYING = new ThreadLocal<>();

    private ExternalReplay() {
    }

    @Internal
    public record Settings(int maxRecords, int maxBytes, boolean remoteEnabled, Duration maxRecordingAge) {
        public Settings {
            if (maxRecords < 1 || maxRecords > 256 || maxBytes < 20 || maxBytes > 65_536
                    || maxRecordingAge == null || maxRecordingAge.compareTo(Duration.ofMillis(100)) < 0
                    || maxRecordingAge.compareTo(Duration.ofMinutes(5)) > 0) {
                throw new IllegalArgumentException("Invalid external replay limits");
            }
        }
    }

    @Internal
    public record Digest(long a, long b, long c, long d) {
    }

    @Internal
    public record ResponseSnapshot(int schemaVersion, List<Long> values, boolean structured, String json) {
        public static final int MAX_FIELDS = 32;
        public static final int MAX_VALUES = 1024;
        public static final int MAX_JSON_BYTES = 16_384;

        public ResponseSnapshot(int schemaVersion, List<Long> values) {
            this(schemaVersion, values, false);
        }

        public ResponseSnapshot(int schemaVersion, List<Long> values, boolean structured) {
            this(schemaVersion, values, structured, null);
        }

        public ResponseSnapshot(int schemaVersion, String json) {
            this(schemaVersion, List.of(), true, java.util.Objects.requireNonNull(json));
        }

        public ResponseSnapshot {
            if (schemaVersion < 0 || values.size() > (structured ? MAX_VALUES : MAX_FIELDS)
                    || (!structured && values.isEmpty())
                    || (schemaVersion == 0 && (structured || values.size() != 1))
                    || (json != null && (!structured || !values.isEmpty() || json.isEmpty()
                    || json.length() > MAX_JSON_BYTES || !StandardCharsets.UTF_8.newEncoder().canEncode(json)
                    || utf8(json).length > MAX_JSON_BYTES))) {
                throw new IllegalArgumentException("Invalid external HTTP snapshot");
            }
            values = List.copyOf(values);
        }

        public boolean object() {
            return schemaVersion > 0;
        }

        @Override
        public String toString() {
            return "ResponseSnapshot[schemaVersion=" + schemaVersion + ", structured=" + structured + "]";
        }
    }

    @Internal
    public record Entry(String registration, Digest key, Digest request, ResponseSnapshot response) {
        public Entry(String registration, Digest key, Digest request, long value) {
            this(registration, key, request, new ResponseSnapshot(0, List.of(value)));
        }

        public long value() {
            if (response.object()) {
                throw new IllegalStateException("External HTTP snapshot is an object");
            }
            return response.values().get(0);
        }

        public int bytes() {
            if (response.json() != null) {
                return Short.BYTES + registration.length() + 8 * Long.BYTES
                        + 2 * Integer.BYTES + Short.BYTES + utf8(response.json()).length;
            }
            return Short.BYTES + registration.length() + 8 * Long.BYTES + Long.BYTES * response.values().size()
                    + (response.object() ? Integer.BYTES + (response.structured() ? Short.BYTES : 1) : 0);
        }
    }

    @Internal
    public record Payload(UUID salt, List<Entry> entries) {
        public Payload {
            entries = List.copyOf(entries);
        }

        public boolean hasObjects() {
            return entries.stream().anyMatch(entry -> entry.response().object());
        }

        public boolean hasStructuredResponses() {
            return entries.stream().anyMatch(entry -> entry.response().structured());
        }

        public boolean hasExtendedJsonResponses() {
            return entries.stream().anyMatch(entry -> entry.response().json() != null);
        }
    }

    @Internal
    public static final class Failure extends IllegalStateException {
        private final Status status;

        Failure(Status status) {
            super(status.name());
            this.status = status;
        }

        public Status status() {
            return status;
        }
    }

    public static Tape recording() {
        return RECORDING.get();
    }

    public static Tape playing() {
        Tape tape = PLAYING.get();
        if (tape == null) {
            throw CandidateExecution.replayFailure(Status.REPLAY_MISSING);
        }
        return tape;
    }

    static Tape active() {
        return CandidateExecution.currentMode() == null ? RECORDING.get() : PLAYING.get();
    }

    static <T, E extends Exception> T record(Tape tape, CandidateExecution.Action<T, E> action) throws E {
        return scope(RECORDING, tape, action);
    }

    static <T, E extends Exception> T play(Tape tape, CandidateExecution.Action<T, E> action) throws E {
        return scope(PLAYING, tape, () -> {
            if (tape != null) {
                tape.ensureOpen();
            }
            T result = action.run();
            if (tape != null) {
                tape.finishPlayback();
            }
            return result;
        });
    }

    private static <T, E extends Exception> T scope(ThreadLocal<Tape> state, Tape tape,
                                                    CandidateExecution.Action<T, E> action) throws E {
        Tape previous = state.get();
        if (previous == null && tape == null) {
            return action.run();
        }
        try {
            if (tape == null) {
                state.remove();
            } else {
                state.set(tape);
            }
            return action.run();
        } finally {
            if (previous == null) {
                state.remove();
            } else {
                state.set(previous);
            }
        }
    }

    @Internal
    public static final class Tape implements AutoCloseable {
        private final UUID salt;
        private final Settings settings;
        private final Map<Digest, Entry> entries = new LinkedHashMap<>();
        private List<Entry> playback;
        private Status failure;
        private int bytes = 2 * Long.BYTES + Integer.BYTES;
        private int cursor;
        private boolean hasObjects;
        private boolean closed;

        Tape(Settings settings) {
            this(settings, UUID.randomUUID());
        }

        private Tape(Settings settings, UUID salt) {
            this.settings = settings;
            this.salt = salt;
        }

        static Tape received(Settings settings, Payload payload) {
            Tape tape = new Tape(settings, payload.salt());
            payload.entries().forEach(tape::add);
            if (tape.failure != null) {
                throw new Failure(tape.failure);
            }
            tape.seal();
            return tape;
        }

        public Digest key(String registration, String businessKey, String repeatKey) {
            if (businessKey == null || businessKey.isBlank() || businessKey.length() > 256
                    || repeatKey == null || repeatKey.isBlank() || repeatKey.length() > 256) {
                throw new Failure(Status.REPLAY_INVALID_KEY);
            }
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(businessKey)
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(repeatKey)) {
                throw new Failure(Status.REPLAY_INVALID_KEY);
            }
            return digest("key", utf8(registration), utf8(businessKey), utf8(repeatKey));
        }

        public Digest digest(String domain, byte[]... parts) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(ByteBuffer.allocate(16).putLong(salt.getMostSignificantBits())
                        .putLong(salt.getLeastSignificantBits()).array(), "HmacSHA256"));
                mac.update(utf8(domain));
                for (byte[] part : parts) {
                    mac.update(ByteBuffer.allocate(4).putInt(part.length).array());
                    mac.update(part);
                }
                ByteBuffer hash = ByteBuffer.wrap(mac.doFinal());
                return new Digest(hash.getLong(), hash.getLong(), hash.getLong(), hash.getLong());
            } catch (GeneralSecurityException impossible) {
                throw new IllegalStateException("External replay digest unavailable", impossible);
            }
        }

        public synchronized void add(Entry entry) {
            if (closed || failure != null) {
                return;
            }
            boolean object = entry.response().object();
            int bytesToAdd = entry.bytes();
            if (object && !hasObjects) {
                bytesToAdd += Integer.BYTES * entries.size();
            } else if (hasObjects && !object) {
                bytesToAdd += Integer.BYTES;
            }
            if (entries.containsKey(entry.key())) {
                reject(Status.REPLAY_DUPLICATE);
            } else if (entries.size() >= settings.maxRecords() || bytesToAdd > settings.maxBytes() - bytes) {
                reject(Status.REPLAY_LIMIT_EXCEEDED);
            } else {
                entries.put(entry.key(), entry);
                bytes += bytesToAdd;
                hasObjects |= object;
            }
        }

        public synchronized void reject(Status reason) {
            if (failure == null) {
                failure = reason;
                entries.clear();
            }
        }

        synchronized Status recordingFailure() {
            return failure;
        }

        synchronized void expireRecording() {
            reject(Status.REPLAY_EXPIRED);
            close();
        }

        synchronized boolean seal() {
            playback = List.copyOf(entries.values());
            return !playback.isEmpty();
        }

        synchronized boolean hasEntries() {
            return !entries.isEmpty();
        }

        public synchronized Payload payload() {
            return closed ? null : new Payload(salt, playback);
        }

        public synchronized long consume(String registration, Digest key, Digest request) {
            var response = consumeSnapshot(registration, key, request);
            if (response.object()) {
                throw CandidateExecution.replayFailure(Status.REPLAY_CONTRACT_MISMATCH);
            }
            return response.values().get(0);
        }

        public synchronized ResponseSnapshot consumeSnapshot(String registration, Digest key, Digest request) {
            ensureOpen();
            Entry match = entries.get(key);
            if (match == null || !match.registration().equals(registration)) {
                throw CandidateExecution.replayFailure(entries.isEmpty() ? Status.REPLAY_MISSING : Status.REPLAY_EXTRA_CALL);
            }
            int index = playback.indexOf(match);
            if (index < cursor) {
                throw CandidateExecution.replayFailure(Status.REPLAY_DUPLICATE);
            }
            if (!match.request().equals(request)) {
                throw CandidateExecution.replayFailure(Status.REPLAY_REQUEST_CHANGED);
            }
            if (index != cursor) {
                throw CandidateExecution.replayFailure(Status.REPLAY_ORDER_CHANGED);
            }
            cursor++;
            return match.response();
        }

        synchronized void finishPlayback() {
            ensureOpen();
            if (cursor != entries.size()) {
                throw CandidateExecution.replayFailure(Status.REPLAY_UNCONSUMED);
            }
        }

        synchronized void ensureOpen() {
            if (closed) {
                throw CandidateExecution.replayFailure(Status.REPLAY_EXPIRED);
            }
        }

        @Override
        public synchronized void close() {
            closed = true;
            entries.clear();
            playback = List.of();
        }
    }

    public static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
