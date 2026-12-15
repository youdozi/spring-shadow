package local.shadow.boot;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;

import local.shadow.ExternalReplay.ResponseSnapshot;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.io.JsonStringEncoder;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.util.JsonRecyclerPools;

import static local.shadow.ExternalReplay.utf8;

public final class ExternalJsonSchema {
    private static final int MAX_DOCUMENT_BYTES = ResponseSnapshot.MAX_JSON_BYTES;
    private static final int MAX_DEPTH = 8;
    private static final int MAX_ARRAY_ITEMS = 256;
    private static final int MAX_STRING_BYTES = 2048;
    private static final int MAX_NUMBER_LENGTH = 48;
    private static final int MAX_PRECISION = 38;
    private static final int MAX_SCALE = 128;
    private static final JsonFactory JSON = JsonFactory.builder()
            .disable(TokenStreamFactory.Feature.INTERN_PROPERTY_NAMES)
            .disable(TokenStreamFactory.Feature.CANONICALIZE_PROPERTY_NAMES)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_DEPTH)
                    .maxNumberLength(MAX_NUMBER_LENGTH).maxStringLength(MAX_STRING_BYTES).maxNameLength(32).build())
            .recyclerPool(JsonRecyclerPools.nonRecyclingPool())
            .build();

    public sealed interface Field permits IntegerField, BooleanField, EnumField, Member {
        String name();

        Value value();
    }

    public record IntegerField(String name, long min, long max) implements Field {
        public IntegerField {
            validateName(name);
            validateRange(min, max);
        }

        @Override public Value value() { return new IntegerValue(min, max); }
    }

    public record BooleanField(String name) implements Field {
        public BooleanField {
            validateName(name);
        }

        @Override public Value value() { return new BooleanValue(); }
    }

    public record EnumField(String name, List<String> choices) implements Field {
        public EnumField {
            validateName(name);
            choices = validatedChoices(choices);
        }

        @Override public Value value() { return new EnumValue(choices); }
    }

    public record Member(String name, Value value) implements Field {
        public Member {
            validateName(name);
            Objects.requireNonNull(value);
        }
    }

    public sealed interface Value permits IntegerValue, BooleanValue, EnumValue, ObjectValue, ArrayValue,
            StringValue, DecimalValue, NullableValue {
    }

    public record IntegerValue(long min, long max) implements Value {
        public IntegerValue {
            validateRange(min, max);
        }
    }

    public record BooleanValue() implements Value {
    }

    public record EnumValue(List<String> choices) implements Value {
        public EnumValue {
            choices = validatedChoices(choices);
        }
    }

    public record StringValue(int maxUtf8Bytes) implements Value {
        public StringValue {
            if (maxUtf8Bytes < 0 || maxUtf8Bytes > MAX_STRING_BYTES) {
                throw new IllegalArgumentException("Invalid external JSON string limit");
            }
        }
    }

    public record DecimalValue() implements Value {
    }

    public record NullableValue(Value value) implements Value {
        public NullableValue {
            Objects.requireNonNull(value);
            if (value instanceof NullableValue) {
                throw new IllegalArgumentException("Repeated external JSON nullable rule");
            }
        }
    }

    public static final class ObjectValue implements Value {
        private final Map<String, Value> members;

        public ObjectValue(List<Field> fields) {
            if (fields.size() > ResponseSnapshot.MAX_FIELDS) {
                throw new IllegalArgumentException("Too many external JSON fields");
            }
            var sorted = new TreeMap<String, Value>();
            for (Field field : fields) {
                if (sorted.putIfAbsent(field.name(), field.value()) != null) {
                    throw new IllegalArgumentException("Duplicate external JSON field");
                }
            }
            members = Collections.unmodifiableMap(sorted);
        }
    }

    public record ArrayValue(Value element, int maxItems) implements Value {
        public ArrayValue {
            Objects.requireNonNull(element);
            if (maxItems < 0 || maxItems > MAX_ARRAY_ITEMS) {
                throw new IllegalArgumentException("Invalid external JSON array limit");
            }
        }
    }

    private final int version;
    private final Value root;
    private final boolean structured;
    private final boolean extended;
    private final int maxValues;
    private final String identity;

    public ExternalJsonSchema(int version, List<Field> fields) {
        this(version, new ObjectValue(fields));
    }

    public static ExternalJsonSchema array(int version, ArrayValue root) {
        return new ExternalJsonSchema(version, root);
    }

    public static ExternalJsonSchema root(int version, Value root) {
        return new ExternalJsonSchema(version, root);
    }

    private ExternalJsonSchema(int version, Value root) {
        Value unwrapped = root instanceof NullableValue nullable ? nullable.value() : root;
        if (version < 1 || root == null || unwrapped instanceof ObjectValue object && object.members.isEmpty()) {
            throw new IllegalArgumentException("Invalid external JSON schema");
        }
        this.version = version;
        this.root = root;
        this.structured = !(root instanceof ObjectValue object)
                || object.members.values().stream().anyMatch(value -> !(value instanceof IntegerValue
                || value instanceof BooleanValue || value instanceof EnumValue));
        var description = new StringBuilder(structured ? "json-tree-v1:" : "json-object:").append(version).append('\n');
        var budget = new SchemaBudget();
        Bounds bounds;
        if (structured) {
            bounds = budget.describe(root, 1, description);
            description.append('\n');
        } else {
            var object = (ObjectValue) root;
            object.members.forEach((name, value) -> {
                description.append(name).append(':');
                budget.describe(value, 2, description);
                description.append('\n');
            });
            bounds = new Bounds(object.members.size(), 0);
        }
        this.maxValues = bounds.nodes();
        this.extended = budget.extended;
        this.identity = (extended ? "json-extended-v1:" : "") + description.append('\n');
    }

    private static void validateName(String name) {
        if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_]{0,31}")) {
            throw new IllegalArgumentException("Invalid external JSON field name");
        }
    }

    private static void validateRange(long min, long max) {
        if (min > max) {
            throw new IllegalArgumentException("Invalid external JSON integer range");
        }
    }

    private static List<String> validatedChoices(List<String> choices) {
        if (choices.isEmpty() || choices.size() > 32) {
            throw new IllegalArgumentException("Invalid external JSON enum choices");
        }
        choices = List.copyOf(choices);
        if (new HashSet<>(choices).size() != choices.size()
                || choices.stream().anyMatch(choice -> !choice.matches("[A-Za-z0-9_-]{1,32}"))) {
            throw new IllegalArgumentException("Invalid external JSON enum choices");
        }
        return choices;
    }

    String identity() {
        return identity;
    }

    ResponseSnapshot decode(byte[] body) {
        if (body.length > MAX_DOCUMENT_BYTES) {
            throw invalid();
        }
        var values = new ArrayList<Object>(Math.min(maxValues, ResponseSnapshot.MAX_FIELDS));
        var reader = new InputStreamReader(new ByteArrayInputStream(body), StandardCharsets.UTF_8.newDecoder());
        try (var parser = JSON.createParser(reader)) {
            read(root, parser, parser.nextToken(), values);
            if (parser.nextToken() != null) {
                throw invalid();
            }
        } catch (RuntimeException malformed) {
            throw invalid();
        }
        if (extended) {
            var output = new StringBuilder();
            render(root, values.iterator(), output::append);
            return new ResponseSnapshot(version, output.toString());
        }
        return new ResponseSnapshot(version, values.stream().map(Long.class::cast).toList(), structured);
    }

    private static void read(Value rule, JsonParser parser, JsonToken token, List<Object> values) {
        switch (rule) {
            case ObjectValue object -> {
                if (token != JsonToken.START_OBJECT) {
                    throw invalid();
                }
                var members = new HashMap<String, List<Object>>();
                while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    String name = parser.currentName();
                    Value child = object.members.get(name);
                    if (child == null || members.containsKey(name)) {
                        throw invalid();
                    }
                    var captured = new ArrayList<Object>();
                    read(child, parser, parser.nextToken(), captured);
                    members.put(name, captured);
                }
                if (parser.currentToken() != JsonToken.END_OBJECT || members.size() != object.members.size()) {
                    throw invalid();
                }
                object.members.keySet().forEach(name -> values.addAll(members.get(name)));
            }
            case NullableValue nullable -> {
                boolean present = token != JsonToken.VALUE_NULL;
                values.add(present);
                if (present) {
                    read(nullable.value(), parser, token, values);
                }
            }
            case StringValue string -> {
                if (token != JsonToken.VALUE_STRING) {
                    throw invalid();
                }
                String value = parser.getText();
                if (value.length() > string.maxUtf8Bytes() || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
                        || utf8(value).length > string.maxUtf8Bytes()) {
                    throw invalid();
                }
                values.add(value);
            }
            case DecimalValue ignored -> {
                if (token != JsonToken.VALUE_NUMBER_INT && token != JsonToken.VALUE_NUMBER_FLOAT) {
                    throw invalid();
                }
                String lexeme = parser.getText();
                if (lexeme.length() > MAX_NUMBER_LENGTH) {
                    throw invalid();
                }
                int exponent = Math.max(lexeme.indexOf('e'), lexeme.indexOf('E'));
                if (exponent >= 0) {
                    int amount = Integer.parseInt(lexeme, exponent + 1, lexeme.length(), 10);
                    if (amount < -MAX_SCALE || amount > MAX_SCALE) {
                        throw invalid();
                    }
                }
                BigDecimal decimal = new BigDecimal(lexeme);
                if (decimal.precision() > MAX_PRECISION || decimal.scale() < -MAX_SCALE
                        || decimal.scale() > MAX_SCALE) {
                    throw invalid();
                }
                values.add(lexeme);
            }
            case ArrayValue array -> {
                if (token != JsonToken.START_ARRAY) {
                    throw invalid();
                }
                int sizeIndex = values.size();
                values.add(0L);
                int size = 0;
                while ((token = parser.nextToken()) != JsonToken.END_ARRAY) {
                    if (token == null || size >= array.maxItems()) {
                        throw invalid();
                    }
                    read(array.element(), parser, token, values);
                    size++;
                }
                values.set(sizeIndex, (long) size);
            }
            default -> {
                long value = readLeaf(rule, parser, token);
                if (!acceptsLeaf(rule, value)) {
                    throw invalid();
                }
                values.add(value);
            }
        }
    }

    private static long readLeaf(Value rule, JsonParser parser, JsonToken token) {
        return switch (rule) {
            case IntegerValue ignored -> {
                if (token != JsonToken.VALUE_NUMBER_INT) {
                    throw invalid();
                }
                yield parser.getLongValue();
            }
            case BooleanValue ignored -> {
                if (token != JsonToken.VALUE_TRUE && token != JsonToken.VALUE_FALSE) {
                    throw invalid();
                }
                yield token == JsonToken.VALUE_TRUE ? 1 : 0;
            }
            case EnumValue choice -> {
                if (token != JsonToken.VALUE_STRING) {
                    throw invalid();
                }
                yield choice.choices().indexOf(parser.getText());
            }
            default -> throw invalid();
        };
    }

    private static boolean acceptsLeaf(Value rule, long value) {
        return switch (rule) {
            case IntegerValue integer -> value >= integer.min() && value <= integer.max();
            case BooleanValue ignored -> value == 0 || value == 1;
            case EnumValue choice -> value >= 0 && value < choice.choices().size();
            default -> false;
        };
    }

    boolean accepts(ResponseSnapshot snapshot) {
        try {
            if (extended) {
                return snapshot.schemaVersion() == version && snapshot.json() != null
                        && snapshot.json().equals(decode(utf8(snapshot.json())).json());
            }
            renderLegacy(snapshot, ignored -> {});
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    byte[] encode(ResponseSnapshot snapshot) {
        if (extended) {
            if (!accepts(snapshot)) {
                throw invalid();
            }
            return utf8(snapshot.json());
        }
        var output = new StringBuilder();
        renderLegacy(snapshot, output::append);
        return utf8(output.toString());
    }

    private void renderLegacy(ResponseSnapshot snapshot, Consumer<String> output) {
        if (extended || snapshot.json() != null || snapshot.schemaVersion() != version || snapshot.structured() != structured
                || snapshot.values().size() > maxValues) {
            throw invalid();
        }
        Iterator<Long> values = snapshot.values().iterator();
        render(root, values, output);
        if (values.hasNext()) {
            throw invalid();
        }
    }

    private static void render(Value rule, Iterator<?> values, Consumer<String> output) {
        switch (rule) {
            case ObjectValue object -> {
                output.accept("{");
                boolean first = true;
                for (var member : object.members.entrySet()) {
                    if (!first) {
                        output.accept(",");
                    }
                    first = false;
                    output.accept("\"" + member.getKey() + "\":");
                    render(member.getValue(), values, output);
                }
                output.accept("}");
            }
            case ArrayValue array -> {
                long size = (Long) next(values);
                if (size < 0 || size > array.maxItems()) {
                    throw invalid();
                }
                output.accept("[");
                for (int index = 0; index < size; index++) {
                    if (index > 0) {
                        output.accept(",");
                    }
                    render(array.element(), values, output);
                }
                output.accept("]");
            }
            case NullableValue nullable -> {
                if ((Boolean) next(values)) {
                    render(nullable.value(), values, output);
                } else {
                    output.accept("null");
                }
            }
            case StringValue ignored -> {
                var quoted = new StringBuilder("\"");
                JsonStringEncoder.getInstance().quoteAsString((String) next(values), quoted);
                output.accept(quoted.append('"').toString());
            }
            case DecimalValue ignored -> output.accept((String) next(values));
            default -> {
                long value = (Long) next(values);
                if (!acceptsLeaf(rule, value)) {
                    throw invalid();
                }
                output.accept(switch (rule) {
                    case IntegerValue ignored -> Long.toString(value);
                    case BooleanValue ignored -> Boolean.toString(value == 1);
                    case EnumValue choice -> "\"" + choice.choices().get((int) value) + "\"";
                    default -> throw invalid();
                });
            }
        }
    }

    private static Object next(Iterator<?> values) {
        if (!values.hasNext()) {
            throw invalid();
        }
        return values.next();
    }

    private record Bounds(int nodes, int bytes) {
        Bounds {
            if (nodes > ResponseSnapshot.MAX_VALUES || bytes > MAX_DOCUMENT_BYTES) {
                throw new IllegalArgumentException("External JSON schema exceeds its expanded size limit");
            }
        }
    }

    private static final class SchemaBudget {
        private int declaredNodes;
        private boolean extended;

        Bounds describe(Value rule, int depth, StringBuilder identity) {
            if (depth > MAX_DEPTH || ++declaredNodes > ResponseSnapshot.MAX_VALUES) {
                throw new IllegalArgumentException("External JSON schema exceeds its depth or item limit");
            }
            return switch (rule) {
                case ObjectValue object -> {
                    identity.append('{');
                    var bounds = new Bounds(1, 2);
                    for (var member : object.members.entrySet()) {
                        identity.append(member.getKey()).append(':');
                        Bounds child = describe(member.getValue(), depth + 1, identity);
                        identity.append(';');
                        bounds = new Bounds(bounds.nodes() + child.nodes(),
                                bounds.bytes() + member.getKey().length() + 3 + child.bytes());
                    }
                    identity.append('}');
                    yield new Bounds(bounds.nodes(), bounds.bytes() + Math.max(0, object.members.size() - 1));
                }
                case ArrayValue array -> {
                    identity.append("array:").append(array.maxItems()).append('[');
                    Bounds child = describe(array.element(), depth + 1, identity);
                    identity.append(']');
                    yield new Bounds(1 + array.maxItems() * child.nodes(),
                            2 + array.maxItems() * child.bytes() + Math.max(0, array.maxItems() - 1));
                }
                case IntegerValue integer -> {
                    identity.append("integer:").append(integer.min()).append(':').append(integer.max());
                    yield new Bounds(1, Math.max(Long.toString(integer.min()).length(), Long.toString(integer.max()).length()));
                }
                case BooleanValue ignored -> {
                    identity.append("boolean");
                    yield new Bounds(1, 5);
                }
                case EnumValue choice -> {
                    identity.append("enum:").append(String.join(",", choice.choices()));
                    yield new Bounds(1, 2 + choice.choices().stream().mapToInt(String::length).max().orElseThrow());
                }
                case StringValue string -> {
                    extended = true;
                    identity.append("string:").append(string.maxUtf8Bytes());
                    yield new Bounds(1, 2 + 6 * string.maxUtf8Bytes());
                }
                case DecimalValue ignored -> {
                    extended = true;
                    identity.append("decimal:").append(MAX_NUMBER_LENGTH).append(':')
                            .append(MAX_PRECISION).append(':').append(MAX_SCALE);
                    yield new Bounds(1, MAX_NUMBER_LENGTH);
                }
                case NullableValue nullable -> {
                    extended = true;
                    identity.append("nullable(");
                    Bounds child = describe(nullable.value(), depth, identity);
                    identity.append(')');
                    yield new Bounds(1 + child.nodes(), Math.max(4, child.bytes()));
                }
            };
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("External JSON response does not match its registered schema");
    }
}
