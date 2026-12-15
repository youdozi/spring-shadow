package local.shadow.boot;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import local.shadow.Mode;
import local.shadow.ExternalReplay;
import local.shadow.Policy;
import local.shadow.RemoteTrace;
import local.shadow.RemoteTrace.Sample;
import local.shadow.Report.BindingReason;
import local.shadow.Report.Key;

final class RemoteWire {
    static final String PATH = "/_shadow/v1/compare";
    static final String EXTERNAL_PATH = "/_shadow/v1/external-replay/compare";
    static final String EXTERNAL_CONTRACT = "Shadow-External-Replay-Contract";
    static final String EXTERNAL_OPERATION = "Shadow-External-Replay-Operation";
    static final String EXTERNAL_OPERATION_CONTRACT = "Shadow-External-Replay-Operation-Contract";
    static final String EXTERNAL_FAILURE = "Shadow-External-Replay-Failure";
    static final int EXTERNAL_REPLAY_FAILED = 424;
    static final String CONTENT_TYPE = "application/octet-stream";
    static final int CANDIDATE_SIDE_EFFECT_BLOCKED = 423;
    private static final int PROTOCOL_VERSION = 1;
    private static final int SCALAR_REPLAY_VERSION = 1;
    private static final int OBJECT_REPLAY_VERSION = 2;
    private static final int STRUCTURED_REPLAY_VERSION = 3;
    private static final int EXTENDED_REPLAY_VERSION = 4;
    private static final int EXTENDED_JSON_TAG = Integer.MIN_VALUE;

    record Header(String operation, int schemaVersion, UUID id) {
        Header(RemoteContract contract, UUID id) {
            this(contract.operation(), contract.schemaVersion(), id);
        }
    }

    record Request(Header header, Map<String, Long> fields, ExternalReplay.Payload externalReplay) {
    }

    static byte[] request(Header header, Map<String, Long> values, int limit) throws IOException {
        return request(header, values, limit, null);
    }

    static byte[] request(Header header, Map<String, Long> values, int limit, ExternalReplay.Payload replay)
            throws IOException {
        return encode(limit, output -> {
            writeHeader(output, header);
            output.writeInt(values.size());
            for (var field : values.entrySet()) {
                output.writeUTF(field.getKey());
                output.writeLong(field.getValue());
            }
            if (replay != null) {
                boolean objects = replay.hasObjects();
                int version = replay.hasExtendedJsonResponses() ? EXTENDED_REPLAY_VERSION
                        : replay.hasStructuredResponses() ? STRUCTURED_REPLAY_VERSION
                        : objects ? OBJECT_REPLAY_VERSION : SCALAR_REPLAY_VERSION;
                output.writeInt(version);
                output.writeLong(replay.salt().getMostSignificantBits());
                output.writeLong(replay.salt().getLeastSignificantBits());
                output.writeInt(replay.entries().size());
                for (ExternalReplay.Entry entry : replay.entries()) {
                    output.writeUTF(entry.registration());
                    writeDigest(output, entry.key());
                    writeDigest(output, entry.request());
                    var snapshot = entry.response();
                    if (snapshot.json() != null) {
                        byte[] json = snapshot.json().getBytes(StandardCharsets.UTF_8);
                        output.writeInt(EXTENDED_JSON_TAG);
                        output.writeInt(snapshot.schemaVersion());
                        output.writeShort(json.length);
                        output.write(json);
                        continue;
                    }
                    if (objects) {
                        // Negative schema versions tag length-prefixed numeric snapshots beginning with version 3.
                        output.writeInt(snapshot.structured() ? -snapshot.schemaVersion() : snapshot.schemaVersion());
                        if (snapshot.structured()) {
                            output.writeShort(snapshot.values().size());
                        } else if (snapshot.object()) {
                            output.writeByte(snapshot.values().size());
                        }
                    }
                    for (long value : snapshot.values()) {
                        output.writeLong(value);
                    }
                }
            }
        });
    }

    static Request readRequest(byte[] body) throws IOException {
        return readRequest(body, null);
    }

    static Request readRequest(byte[] body, ExternalReplay.Settings replay) throws IOException {
        DataInputStream input = reader(body);
        Header header = readHeader(input);
        int count = readCount(input, body.length / 11);
        Map<String, Long> fields = new LinkedHashMap<>();
        for (int index = 0; index < count; index++) {
            String field = input.readUTF();
            if (!RemoteContract.identifier(field) || fields.putIfAbsent(field, input.readLong()) != null) {
                throw new IOException("Invalid remote request fields");
            }
        }
        ExternalReplay.Payload payload = replay == null ? null : readExternal(input, replay);
        requireEnd(input);
        return new Request(header, Map.copyOf(fields), payload);
    }

    private static ExternalReplay.Payload readExternal(DataInputStream input, ExternalReplay.Settings settings) throws IOException {
        int version = input.readInt();
        if (version < SCALAR_REPLAY_VERSION || version > EXTENDED_REPLAY_VERSION
                || input.available() > settings.maxBytes()) {
            throw new IOException("Invalid external replay version or size");
        }
        var salt = new UUID(input.readLong(), input.readLong());
        if (salt.version() != 4 || salt.variant() != 2) {
            throw new IOException("Invalid external replay salt");
        }
        int minimumEntryBytes = version >= STRUCTURED_REPLAY_VERSION ? 73 : 75;
        int count = readCount(input, Math.min(settings.maxRecords(), input.available() / minimumEntryBytes));
        var entries = new ArrayList<ExternalReplay.Entry>(count);
        var keys = new java.util.HashSet<ExternalReplay.Digest>();
        for (int index = 0; index < count; index++) {
            int registrationBytes = input.readUnsignedShort();
            if (registrationBytes < 1 || registrationBytes > 48) {
                throw new IOException("Invalid external replay registration");
            }
            String registration = new String(input.readNBytes(registrationBytes), StandardCharsets.US_ASCII);
            var key = readDigest(input);
            var request = readDigest(input);
            if (!registration.matches("[a-z][a-z0-9-]{0,47}") || !keys.add(key)) {
                throw new IOException("Invalid external replay entry");
            }
            int schemaVersion = version == SCALAR_REPLAY_VERSION ? 0 : input.readInt();
            if (schemaVersion == EXTENDED_JSON_TAG && version == EXTENDED_REPLAY_VERSION) {
                int extendedSchema = input.readInt();
                int length = input.readUnsignedShort();
                if (extendedSchema < 1 || length < 1 || length > ExternalReplay.ResponseSnapshot.MAX_JSON_BYTES
                        || length > input.available()) {
                    throw new IOException("Invalid external replay JSON snapshot");
                }
                String json = StandardCharsets.UTF_8.newDecoder()
                        .decode(ByteBuffer.wrap(input.readNBytes(length))).toString();
                entries.add(new ExternalReplay.Entry(registration, key, request,
                        new ExternalReplay.ResponseSnapshot(extendedSchema, json)));
                continue;
            }
            boolean structured = schemaVersion < 0;
            if (structured && (version < STRUCTURED_REPLAY_VERSION || schemaVersion == EXTENDED_JSON_TAG)) {
                throw new IOException("Invalid external replay schema version");
            }
            int fields = structured ? input.readUnsignedShort() : schemaVersion > 0 ? input.readUnsignedByte() : 1;
            int maxFields = structured ? ExternalReplay.ResponseSnapshot.MAX_VALUES : ExternalReplay.ResponseSnapshot.MAX_FIELDS;
            if ((!structured && fields == 0) || fields > maxFields || fields > input.available() / Long.BYTES) {
                throw new IOException("Invalid external replay snapshot");
            }
            var values = new ArrayList<Long>(fields);
            for (int field = 0; field < fields; field++) {
                values.add(input.readLong());
            }
            entries.add(new ExternalReplay.Entry(registration, key, request,
                    new ExternalReplay.ResponseSnapshot(Math.abs(schemaVersion), values, structured)));
        }
        var payload = new ExternalReplay.Payload(salt, entries);
        if (payload.hasObjects() != (version != SCALAR_REPLAY_VERSION)
                || payload.hasStructuredResponses() != (version >= STRUCTURED_REPLAY_VERSION)
                || payload.hasExtendedJsonResponses() != (version == EXTENDED_REPLAY_VERSION)) {
            throw new IOException("Invalid external replay version");
        }
        return payload;
    }

    private static void writeDigest(DataOutputStream output, ExternalReplay.Digest digest) throws IOException {
        output.writeLong(digest.a());
        output.writeLong(digest.b());
        output.writeLong(digest.c());
        output.writeLong(digest.d());
    }

    private static ExternalReplay.Digest readDigest(DataInputStream input) throws IOException {
        return new ExternalReplay.Digest(input.readLong(), input.readLong(), input.readLong(), input.readLong());
    }

    static byte[] response(Header header, RemoteTrace trace, int limit) throws IOException {
        return response(header, trace, limit, false);
    }

    static byte[] response(Header header, RemoteTrace trace, int limit, boolean bound) throws IOException {
        return response(header, trace, limit, bound, false);
    }

    static byte[] response(Header header, RemoteTrace trace, int limit, boolean bound, boolean beanBound) throws IOException {
        return encode(limit, output -> {
            writeHeader(output, header);
            if (bound) {
                output.writeInt(trace.bindingMismatches().size());
                for (String stepId : trace.bindingMismatches().stream().sorted().toList()) {
                    output.writeUTF(stepId);
                    if (beanBound) {
                        int flags = 0;
                        for (BindingReason reason : trace.bindingReasons().get(stepId)) {
                            flags |= reasonFlag(reason);
                        }
                        output.writeByte(flags);
                    }
                }
                if (!trace.bindingMismatches().isEmpty()) {
                    return;
                }
            }
            writeSample(output, trace.result());
            output.writeInt(trace.steps().size());
            for (var step : trace.steps().entrySet()) {
                output.writeUTF(step.getKey().stepId());
                output.writeUTF(step.getKey().repeatKey());
                writeSample(output, step.getValue());
            }
        });
    }

    static RemoteTrace readResponse(byte[] body, Header expected, RemoteContract contract, int maxSteps, boolean bound)
            throws IOException {
        return readResponse(body, expected, contract, maxSteps, bound, false);
    }

    static RemoteTrace readResponse(byte[] body, Header expected, RemoteContract contract, int maxSteps, boolean bound,
                                    boolean beanBound) throws IOException {
        DataInputStream input = reader(body);
        if (!expected.equals(readHeader(input))) {
            throw new IOException("Remote response does not match the request");
        }
        if (bound) {
            int mismatches = readCount(input, Math.min(contract.steps().size(), body.length / 3));
            if (mismatches > 0) {
                Map<String, Set<BindingReason>> reasons = new LinkedHashMap<>();
                for (int index = 0; index < mismatches; index++) {
                    String id = input.readUTF();
                    if (!contract.steps().contains(id) || reasons.containsKey(id)) {
                        throw new IOException("Invalid remote method binding mismatch");
                    }
                    reasons.put(id, beanBound ? readReasons(input) : Set.of(BindingReason.METHOD));
                }
                requireEnd(input);
                return new RemoteTrace(null, Map.of(), reasons);
            }
        }
        Sample result = readSample(input);
        int count = readCount(input, Math.min(maxSteps, body.length / 23));
        int remaining = maxSteps;
        Map<Key, Sample> steps = new LinkedHashMap<>();
        for (int index = 0; index < count; index++) {
            Key key = new Key(input.readUTF(), input.readUTF());
            contract.checkStep(key);
            Sample sample = readSample(input);
            remaining -= sample.count();
            if (remaining < 0 || sample.policy().mode() == Mode.OFF || steps.putIfAbsent(key, sample) != null) {
                throw new IOException("Invalid remote step observations");
            }
        }
        requireEnd(input);
        return new RemoteTrace(result, steps);
    }

    private static int reasonFlag(BindingReason reason) {
        return switch (reason) {
            case METHOD -> 1;
            case BEAN_INSTANCE -> 2;
            case BEAN_IDENTITY_UNAVAILABLE -> 4;
        };
    }

    private static Set<BindingReason> readReasons(DataInputStream input) throws IOException {
        int flags = input.readUnsignedByte();
        Set<BindingReason> reasons = EnumSet.noneOf(BindingReason.class);
        for (BindingReason reason : BindingReason.values()) {
            int flag = reasonFlag(reason);
            if ((flags & flag) != 0) {
                reasons.add(reason);
                flags ^= flag;
            }
        }
        if (flags != 0 || reasons.isEmpty()) {
            throw new IOException("Invalid remote binding reason");
        }
        return reasons;
    }
    private static DataInputStream reader(byte[] body) {
        return new DataInputStream(new ByteArrayInputStream(body));
    }

    private static void writeHeader(DataOutputStream output, Header header) throws IOException {
        output.writeInt(PROTOCOL_VERSION);
        output.writeUTF(header.operation());
        output.writeInt(header.schemaVersion());
        output.writeLong(header.id().getMostSignificantBits());
        output.writeLong(header.id().getLeastSignificantBits());
    }

    private static Header readHeader(DataInputStream input) throws IOException {
        if (input.readInt() != PROTOCOL_VERSION) {
            throw new IOException("Unsupported remote protocol version");
        }
        String operation = input.readUTF();
        int schema = input.readInt();
        UUID id = new UUID(input.readLong(), input.readLong());
        if (!RemoteContract.identifier(operation) || schema < 1 || id.version() != 4 || id.variant() != 2) {
            throw new IOException("Invalid remote request identity");
        }
        return new Header(operation, schema, id);
    }

    private static void writeSample(DataOutputStream output, Sample sample) throws IOException {
        output.writeUTF(sample.policy().mode().name());
        output.writeLong(sample.policy().absoluteTolerance().toNanos());
        output.writeDouble(sample.policy().relativeTolerance());
        output.writeInt(sample.count());
        output.writeBoolean(sample.succeeded());
        if (sample.policy().mode().valueEnabled() && sample.succeeded()) {
            output.writeBoolean(sample.value() != null);
            if (sample.value() != null) {
                output.writeLong(sample.value());
            }
        }
        if (sample.policy().mode().timeEnabled() && sample.count() == 1) {
            output.writeLong(sample.nanos());
        }
    }

    private static Sample readSample(DataInputStream input) throws IOException {
        Mode mode = Mode.valueOf(input.readUTF());
        Policy policy = new Policy(mode, Duration.ofNanos(input.readLong()), input.readDouble());
        int count = input.readInt();
        boolean succeeded = input.readBoolean();
        Long value = mode.valueEnabled() && succeeded && input.readBoolean() ? input.readLong() : null;
        Long nanos = mode.timeEnabled() && count == 1 ? input.readLong() : null;
        return new Sample(policy, count, value, nanos, succeeded);
    }

    private static int readCount(DataInputStream input, int max) throws IOException {
        int count = input.readInt();
        if (count < 0 || count > max) {
            throw new IOException("Remote collection exceeds limit");
        }
        return count;
    }

    private static void requireEnd(DataInputStream input) throws IOException {
        if (input.read() != -1) {
            throw new IOException("Unexpected data after remote message");
        }
    }

    private static byte[] encode(int limit, Writer writer) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(new java.io.OutputStream() {
            @Override
            public void write(int value) throws IOException {
                requireCapacity(1);
                bytes.write(value);
            }

            @Override
            public void write(byte[] buffer, int offset, int size) throws IOException {
                requireCapacity(size);
                bytes.write(buffer, offset, size);
            }

            private void requireCapacity(int size) throws IOException {
                if (size > limit - bytes.size()) {
                    throw new PayloadTooLarge();
                }
            }
        })) {
            writer.write(output);
        }
        return bytes.toByteArray();
    }

    static final class PayloadTooLarge extends IOException {
        PayloadTooLarge() {
            super("Remote message exceeds limit");
        }
    }

    @FunctionalInterface
    private interface Writer {
        void write(DataOutputStream output) throws IOException;
    }
}
