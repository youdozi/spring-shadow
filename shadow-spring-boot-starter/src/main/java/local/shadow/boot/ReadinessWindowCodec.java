package local.shadow.boot;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.TreeMap;

import local.shadow.ComparisonWindows;
import local.shadow.ComparisonWindows.Count;
import local.shadow.ComparisonWindows.Evidence;
import local.shadow.ComparisonWindows.Window;

final class ReadinessWindowCodec {
    static final int MAX_SIZE = 2_000_000;

    /** The stored order of version 1. Adding, removing or moving an entry needs a new version number. */
    private static final List<Count> COUNTS = List.of(Count.OPPORTUNITIES, Count.FIXED_SKIP, Count.ADAPTIVE_RATE_SKIP,
            Count.ADAPTIVE_QUEUE_SKIP, Count.CAPACITY_SKIP, Count.INVALID_RATE, Count.BASELINE_ERROR,
            Count.SKIPPED_BASELINE_ERROR, Count.FAILED, Count.BLOCKED, Count.UNUSABLE, Count.MATCH, Count.MISMATCH,
            Count.COLLECTOR_ERROR);

    private ReadinessWindowCodec() {
    }

    static String encode(Window window) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeByte(1);
            output.writeLong(window.start());
            output.writeBoolean(window.complete());
            output.writeByte(window.operations().size());
            for (var entry : new TreeMap<>(window.operations()).entrySet()) {
                output.writeUTF(entry.getKey());
                var counts = entry.getValue().counts();
                for (Count count : COUNTS) {
                    output.writeLong(counts.getOrDefault(count, 0L));
                }
                writeBuckets(output, entry.getValue().baseline());
                writeBuckets(output, entry.getValue().candidate());
                writeSlices(output, entry.getValue().offeredBySlice());
                writeSlices(output, entry.getValue().validBySlice());
            }
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private static void writeBuckets(DataOutputStream output, Map<Integer, Long> buckets) throws IOException {
        output.writeShort(buckets.size());
        for (var entry : new TreeMap<>(buckets).entrySet()) {
            output.writeShort(entry.getKey());
            output.writeLong(entry.getValue());
        }
    }

    private static void writeSlices(DataOutputStream output, List<Long> slices) throws IOException {
        for (long value : slices) {
            output.writeLong(value);
        }
    }

    static Window decode(String data) throws IOException {
        if (data.length() > MAX_SIZE) {
            throw new IOException("Window exceeds the storage limit");
        }
        try (var input = new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(data)))) {
            if (input.readUnsignedByte() != 1) {
                throw new IOException("Unknown comparison window version");
            }
            long start = input.readLong();
            boolean complete = input.readBoolean();
            int size = input.readUnsignedByte();
            if (size == 0 || size > 17) {
                throw new IOException("Invalid operation count");
            }
            var operations = new HashMap<String, Evidence>();
            for (int i = 0; i < size; i++) {
                String name = input.readUTF();
                if ((!ComparisonWindows.validOperation(name) && !ComparisonWindows.OTHER.equals(name))
                        || operations.containsKey(name)) {
                    throw new IOException("Invalid window operation");
                }
                var counts = new EnumMap<Count, Long>(Count.class);
                for (Count count : COUNTS) {
                    long value = input.readLong();
                    if (value != 0) {
                        counts.put(count, value);
                    }
                }
                operations.put(name, new Evidence(counts, readBuckets(input), readBuckets(input), readSlices(input),
                        readSlices(input)));
            }
            if (input.read() != -1) {
                throw new IOException("Unexpected comparison window data");
            }
            return new Window(start, complete, operations);
        }
    }

    private static Map<Integer, Long> readBuckets(DataInputStream input) throws IOException {
        int size = input.readUnsignedShort();
        if (size > 3712) {
            throw new IOException("Invalid comparison timing bucket count");
        }
        var buckets = new HashMap<Integer, Long>();
        for (int i = 0; i < size; i++) {
            if (buckets.putIfAbsent(input.readUnsignedShort(), input.readLong()) != null) {
                throw new IOException("Duplicate comparison timing bucket");
            }
        }
        return buckets;
    }

    private static List<Long> readSlices(DataInputStream input) throws IOException {
        var values = new ArrayList<Long>(ComparisonWindows.SLICES);
        for (int slice = 0; slice < ComparisonWindows.SLICES; slice++) {
            values.add(input.readLong());
        }
        return values;
    }
}
