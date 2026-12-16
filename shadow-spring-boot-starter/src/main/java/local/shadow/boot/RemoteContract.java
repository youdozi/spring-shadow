package local.shadow.boot;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

import local.shadow.RemoteTrace;
import local.shadow.Report.Key;

public record RemoteContract(String operation, int schemaVersion, Set<String> inputFields, Set<String> steps,
                             BiFunction<Key, Object, Long> values) {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.@-]+");

    public RemoteContract(String operation, int schemaVersion, Set<String> inputFields, Set<String> steps) {
        this(operation, schemaVersion, inputFields, steps, RemoteContract::integerValue);
    }

    public RemoteContract {
        inputFields = Set.copyOf(inputFields);
        steps = Set.copyOf(steps);
        Objects.requireNonNull(values);
        if (schemaVersion < 1 || !identifier(operation)
                || inputFields.stream().anyMatch(name -> !identifier(name))
                || steps.stream().anyMatch(name -> !identifier(name))) {
            throw new IllegalArgumentException("Invalid remote operation contract");
        }
    }

    RemoteTrace.Projection projection() {
        return new RemoteTrace.Projection() {
            @Override
            public void checkStep(Key key) {
                RemoteContract.this.checkStep(key);
            }

            @Override
            public Long value(Key key, Object value) {
                return values.apply(key, value);
            }
        };
    }

    void checkStep(Key key) {
        if (!steps.contains(key.stepId()) || !identifier(key.repeatKey())) {
            throw new IllegalArgumentException("Unregistered remote step or invalid repeat key");
        }
    }

    void validateFields(Map<String, Long> fields) {
        if (!fields.keySet().equals(inputFields)) {
            throw new IllegalArgumentException("Unexpected remote input fields");
        }
    }

    String externalIdentity() {
        String schema = operation + ":" + schemaVersion + ":" + String.join(",", new java.util.TreeSet<>(inputFields))
                + ":" + String.join(",", new java.util.TreeSet<>(steps));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(schema.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("External operation contract digest unavailable", impossible);
        }
    }

    static boolean identifier(String value) {
        return value != null && !value.isEmpty() && value.length() <= 64 && IDENTIFIER.matcher(value).matches();
    }

    private static Long integerValue(Key key, Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Integer number) {
            return number.longValue();
        }
        if (value instanceof Long number) {
            return number;
        }
        throw new IllegalArgumentException("Remote comparison requires a registered numeric projection");
    }
}
