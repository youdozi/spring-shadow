package local.shadow.boot;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import local.shadow.ComparisonRules;
import local.shadow.Report.FieldChange;
import local.shadow.Report.Key;
import local.shadow.ValueComparator;

final class RecordValueComparator implements ValueComparator {
    private static final int MAX_DEPTH = 4;
    private static final int MAX_FIELDS = 8;
    private static final int MAX_VISITED = 64;
    private static final int MAX_PATH_LENGTH = 120;
    private static final int MAX_PREVIEW_LENGTH = 80;
    private static final Set<Class<?>> WRAPPERS = Set.of(Boolean.class, Byte.class, Short.class, Integer.class,
            Long.class, Float.class, Double.class, Character.class);

    private static final List<String> SENSITIVE_NAMES = List.of("password", "passphrase", "secret", "token",
            "credential", "authorization", "apikey", "privatekey", "cookie", "cardnumber", "cvv", "ssn");

    private final Set<String> valuePaths;
    private final Set<String> maskedPaths;
    private final ComparisonRules rules;

    RecordValueComparator(DifferenceProperties properties) {
        this(properties, ComparisonRules.NONE);
    }

    RecordValueComparator(DifferenceProperties properties, ComparisonRules rules) {
        valuePaths = Set.copyOf(properties.valuePaths());
        maskedPaths = Set.copyOf(properties.maskedPaths());
        this.rules = rules;
    }

    @Override
    public boolean matches(String operation, Key key, Object baseline, Object candidate) throws Exception {
        return rules.matches(operation, key, baseline, candidate);
    }

    @Override
    public boolean matches(String operation, Key key, Object baseline, Object candidate,
                           Consumer<ComparisonRules.Applied> applied) throws Exception {
        return rules.matches(operation, key, baseline, candidate, applied);
    }

    @Override
    public List<FieldChange> differences(String operation, Object baseline, Object candidate) {
        var changes = new ArrayList<FieldChange>();
        inspect(baseline, candidate, "", false, 1, new int[] {MAX_VISITED}, changes);
        return changes;
    }

    private void inspect(Object baseline, Object candidate, String parent, boolean parentMasked, int depth, int[] remaining,
                         List<FieldChange> changes) {
        if (baseline == null || candidate == null || baseline == candidate || depth > MAX_DEPTH
                || baseline.getClass() != candidate.getClass() || !baseline.getClass().isRecord()) {
            return;
        }
        for (var component : baseline.getClass().getRecordComponents()) {
            if (remaining[0] == 0 || changes.size() == MAX_FIELDS) {
                return;
            }
            remaining[0]--;
            String name = component.getName();
            String path = parent.isEmpty() ? name : parent + "." + name;
            if (path.length() > MAX_PATH_LENGTH || !name.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
                continue;
            }
            Object before;
            Object after;
            try {
                var field = baseline.getClass().getDeclaredField(name);
                if (!field.trySetAccessible()) {
                    continue;
                }
                before = field.get(baseline);
                after = field.get(candidate);
                if (rules != ComparisonRules.NONE && rules.matchesAt(path, before, after)) {
                    continue;
                }
            } catch (ReflectiveOperationException | SecurityException ignored) {
                continue;
            }
            if (before == after) {
                continue;
            }
            boolean masked = parentMasked || maskedPaths.contains(path);
            if (!masked && !valuePaths.isEmpty()) {
                String normalized = name.toLowerCase(Locale.ROOT).replace("_", "").replace("$", "");
                masked = SENSITIVE_NAMES.stream().anyMatch(normalized::contains);
            }
            if (before == null || after == null || scalar(before) && scalar(after) && !Objects.equals(before, after)) {
                boolean share = !masked && valuePaths.contains(path);
                changes.add(new FieldChange(path, share ? preview(before) : null, share ? preview(after) : null));
            } else {
                inspect(before, after, path, masked, depth + 1, remaining, changes);
            }
        }
    }

    private static boolean scalar(Object value) {
        return value instanceof String || value instanceof Enum<?> || WRAPPERS.contains(value.getClass());
    }

    private static String preview(Object value) {
        if (value == null) {
            return "null";
        }
        if (!scalar(value)) {
            return null;
        }
        String text = value instanceof Enum<?> constant ? constant.name() : String.valueOf(value);
        if (value instanceof String || value instanceof Character) {
            return "\"" + singleLine(text, MAX_PREVIEW_LENGTH - 2) + "\"";
        }
        return singleLine(text, MAX_PREVIEW_LENGTH);
    }

    private static String singleLine(String text, int limit) {
        var result = new StringBuilder(limit);
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            int type = Character.getType(codePoint);
            String escaped = switch (codePoint) {
                case '"' -> "\\\"";
                case '\\' -> "\\\\";
                default -> switch (type) {
                    case Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                         Character.SURROGATE -> "�";
                    default -> Character.toString(codePoint);
                };
            };
            offset += Character.charCount(codePoint);
            if (result.length() + escaped.length() + (offset < text.length() ? 1 : 0) > limit) {
                return result.append('…').toString();
            }
            result.append(escaped);
        }
        return result.toString();
    }
}
