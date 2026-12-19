package local.shadow;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Opt-in comparison of record components, array elements and list elements. */
public final class ComparisonRules implements ValueComparator {
    private static final Pattern PATH = Pattern.compile("(?:\\$|[A-Za-z_$][A-Za-z0-9_$]*)(?:\\[\\])*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*(?:\\[\\])*)*");
    private static final int MAX_UNORDERED_SIZE = 128;
    private static final int MAX_VISITS = 100_000;
    public static final ComparisonRules NONE = new ComparisonRules(List.of());

    public enum Kind { IGNORE, NUMERIC_TOLERANCE, TIME_TOLERANCE, UNORDERED }

    /** Contains only the declared rule identity. */
    public record Applied(String path, Kind kind) {
        public Applied {
            if (!validPath(path) || kind == null) {
                throw new IllegalArgumentException("Invalid applied comparison rule");
            }
        }
    }

    public record Rule(String path, Kind kind, BigDecimal numericTolerance, Duration timeTolerance) {
        public Rule {
            if (!validPath(path) || kind == null || (kind == Kind.IGNORE && path.equals("$"))
                    || (kind == Kind.NUMERIC_TOLERANCE ? numericTolerance == null || numericTolerance.signum() < 0
                            : numericTolerance != null)
                    || (kind == Kind.TIME_TOLERANCE ? timeTolerance == null || timeTolerance.isNegative()
                            : timeTolerance != null)) {
                throw new IllegalArgumentException("Invalid comparison rule");
            }
        }

        public static Rule ignore(String path) {
            return new Rule(path, Kind.IGNORE, null, null);
        }

        public static Rule numeric(String path, BigDecimal absoluteTolerance) {
            return new Rule(path, Kind.NUMERIC_TOLERANCE, absoluteTolerance, null);
        }

        public static Rule time(String path, Duration absoluteTolerance) {
            return new Rule(path, Kind.TIME_TOLERANCE, null, absoluteTolerance);
        }

        public static Rule unordered(String path) {
            return new Rule(path, Kind.UNORDERED, null, null);
        }
    }

    private static boolean validPath(String path) {
        return path != null && path.length() <= 120 && !path.startsWith("$.") && PATH.matcher(path).matches();
    }

    private record Configured(Rule rule, Applied identity) {
        Configured(Rule rule) {
            this(rule, new Applied(rule.path(), rule.kind()));
        }
    }

    private final Map<String, Configured> rules;

    public ComparisonRules(Collection<Rule> declarations) {
        if (declarations.size() > 64) {
            throw new IllegalArgumentException("At most 64 comparison rules are supported");
        }
        var indexed = new LinkedHashMap<String, Configured>();
        for (Rule rule : declarations) {
            if (indexed.putIfAbsent(rule.path(), new Configured(rule)) != null) {
                throw new IllegalArgumentException("Each comparison path can have only one rule");
            }
        }
        rules = Map.copyOf(indexed);
    }

    @Override
    public boolean matches(String operation, Report.Key key, Object baseline, Object candidate) throws Exception {
        return matches(operation, key, baseline, candidate, ignored -> {});
    }

    @Override
    public boolean matches(String operation, Report.Key key, Object baseline, Object candidate,
                           Consumer<Applied> applied) throws Exception {
        return matchesAt("$", baseline, candidate, applied);
    }

    public boolean matchesAt(String path, Object baseline, Object candidate) throws ReflectiveOperationException {
        return matchesAt(path, baseline, candidate, ignored -> {});
    }

    private boolean matchesAt(String path, Object baseline, Object candidate, Consumer<Applied> applied)
            throws ReflectiveOperationException {
        return rules.isEmpty() ? Objects.deepEquals(baseline, candidate)
                : new Comparison(applied).matches(path, baseline, candidate);
    }

    private final class Comparison {
        private final Consumer<Applied> applied;
        private int remaining = MAX_VISITS;

        Comparison(Consumer<Applied> applied) {
            this.applied = applied;
        }

        boolean matches(String path, Object left, Object right) throws ReflectiveOperationException {
            if (--remaining < 0) {
                throw new IllegalArgumentException("Comparison rule evaluation limit reached");
            }
            Configured configured = rules.get(path);
            Rule rule = configured == null ? null : configured.rule();
            if (rule != null && rule.kind() == Kind.IGNORE) {
                applied.accept(configured.identity());
                return true;
            }
            if (left == null || right == null) {
                return left == right;
            }
            if (rule != null && rule.kind() == Kind.NUMERIC_TOLERANCE) {
                BigDecimal a = decimal(left);
                BigDecimal b = decimal(right);
                if (a != null && b != null) {
                    applied.accept(configured.identity());
                    return a.subtract(b).abs().compareTo(rule.numericTolerance()) <= 0;
                }
            }
            if (rule != null && rule.kind() == Kind.TIME_TOLERANCE) {
                if (left instanceof Duration a && right instanceof Duration b) {
                    applied.accept(configured.identity());
                    try {
                        return (a.compareTo(b) >= 0 ? a.minus(b) : b.minus(a)).compareTo(rule.timeTolerance()) <= 0;
                    } catch (ArithmeticException overflow) {
                        return false;
                    }
                }
                Duration distance = distance(left, right);
                if (distance != null) {
                    applied.accept(configured.identity());
                    return distance.abs().compareTo(rule.timeTolerance()) <= 0;
                }
            }
            boolean unordered = rule != null && rule.kind() == Kind.UNORDERED;
            String elementPath = path + "[]";
            if (unordered || hasRuleAtOrUnder(elementPath)) {
                int size = sequenceSize(left);
                if (size >= 0 && sequenceSize(right) >= 0) {
                    if (unordered) {
                        applied.accept(configured.identity());
                    }
                    if (size != sequenceSize(right)) {
                        return false;
                    }
                    if (size > (unordered ? MAX_UNORDERED_SIZE : remaining)) {
                        throw new IllegalArgumentException("Comparison sequence exceeds evaluation limit");
                    }
                    Object[] a = elements(left, size);
                    Object[] b = elements(right, size);
                    if (unordered) {
                        return unordered(elementPath, a, b);
                    }
                    boolean equal = true;
                    for (int i = 0; i < size; i++) {
                        equal &= matches(elementPath, a[i], b[i]);
                    }
                    return equal;
                }
            }
            Class<?> type = left.getClass();
            String prefix = path.equals("$") ? "" : path + ".";
            if (type == right.getClass() && type.isRecord() && hasRecordRules(prefix)) {
                boolean equal = true;
                for (var component : type.getRecordComponents()) {
                    var field = type.getDeclaredField(component.getName());
                    if (!field.trySetAccessible()) {
                        throw new IllegalAccessException("Record component is inaccessible");
                    }
                    equal &= matches(prefix + component.getName(), field.get(left), field.get(right));
                }
                return equal;
            }
            return Objects.deepEquals(left, right);
        }

        private boolean unordered(String path, Object[] left, Object[] right) throws ReflectiveOperationException {
            int size = left.length;
            // Tolerance can create overlapping matches. Find a one-to-one assignment.
            boolean[][] edges = new boolean[size][size];
            for (int i = 0; i < size; i++) {
                for (int j = 0; j < size; j++) {
                    edges[i][j] = matches(path, left[i], right[j]);
                }
            }
            int[] assignments = new int[size];
            Arrays.fill(assignments, -1);
            for (int i = 0; i < size; i++) {
                if (!assign(i, edges, assignments, new boolean[size])) {
                    return false;
                }
            }
            return true;
        }

    }

    private boolean hasRuleAtOrUnder(String path) {
        return rules.keySet().stream().anyMatch(rule -> rule.equals(path) || rule.startsWith(path + ".")
                || rule.startsWith(path + "[]"));
    }

    private boolean hasRecordRules(String prefix) {
        return rules.keySet().stream().anyMatch(rule -> prefix.isEmpty() ? !rule.equals("$") && !rule.startsWith("$[]")
                : rule.startsWith(prefix));
    }

    private static boolean assign(int left, boolean[][] edges, int[] assignments, boolean[] seen) {
        for (int right = 0; right < assignments.length; right++) {
            if (edges[left][right] && !seen[right]) {
                seen[right] = true;
                if (assignments[right] == -1 || assign(assignments[right], edges, assignments, seen)) {
                    assignments[right] = left;
                    return true;
                }
            }
        }
        return false;
    }

    private static int sequenceSize(Object value) {
        if (value instanceof List<?> list) {
            return list.size();
        }
        return value.getClass().isArray() ? Array.getLength(value) : -1;
    }

    private static Object[] elements(Object value, int size) {
        if (value instanceof List<?> list) {
            return list.toArray();
        }
        var elements = new Object[size];
        for (int i = 0; i < size; i++) {
            elements[i] = Array.get(value, i);
        }
        return elements;
    }

    private static BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof BigInteger integer) {
            return new BigDecimal(integer);
        }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof Double d && Double.isFinite(d) || value instanceof Float f && Float.isFinite(f)) {
            return new BigDecimal(value.toString());
        }
        return null;
    }

    private static Duration distance(Object left, Object right) {
        Instant a = instant(left);
        Instant b = instant(right);
        return a == null || b == null ? null : Duration.between(a, b);
    }

    private static Instant instant(Object value) {
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offset) {
            return offset.toInstant();
        }
        return value instanceof ZonedDateTime zoned ? zoned.toInstant() : null;
    }
}
