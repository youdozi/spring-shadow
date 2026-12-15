package local.shadow.boot;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ShadowContractTest {
    private static final String YAML = """
            operation: order
            version: 4
            schemaVersion: 1
            absoluteToleranceNanos: 1000000
            relativeTolerance: 0.20
            inputs:
              - {id: amount, type: INT64, unit: KRW}
              - {id: code, type: INT64, unit: code}
            final: {mode: BOTH, type: INT64, unit: KRW}
            steps:
              - {id: price, required: true, mode: BOTH, type: INT64, unit: KRW}
              - {id: timing, required: false, mode: TIME, type: NONE, unit: ns}
            """;

    @Test
    void validatesWireIdentifiersWithTheOriginalAsciiGrammar() {
        assertThat(RemoteContract.identifier(null)).isFalse();
        assertThat(RemoteContract.identifier("")).isFalse();
        assertThat(RemoteContract.identifier("a".repeat(64))).isTrue();
        assertThat(RemoteContract.identifier("a".repeat(65))).isFalse();
        var grammar = java.util.regex.Pattern.compile("[A-Za-z0-9_.@-]+");
        for (int codeUnit = Character.MIN_VALUE; codeUnit <= Character.MAX_VALUE; codeUnit++) {
            String identifier = "a" + (char) codeUnit + "Z";
            org.junit.jupiter.api.Assertions.assertEquals(grammar.matcher(identifier).matches(),
                    RemoteContract.identifier(identifier), () -> "Unexpected match for " + identifier);
        }
    }

    @Test
    void normalizesEquivalentYamlToTheSameSha256() {
        String reordered = """
                # Equivalent producer
                steps:
                  - unit: ns
                    type: NONE
                    mode: TIME
                    required: false
                    id: timing
                  - {unit: KRW, mode: BOTH, type: INT64, required: true, id: price}
                final: {type: INT64, mode: BOTH, unit: KRW}
                inputs: [{unit: code, id: code, type: INT64}, {unit: KRW, id: amount, type: INT64}]
                relativeTolerance: 0.2
                absoluteToleranceNanos: 1_000_000
                schemaVersion: 1
                version: 4
                operation: "order"
                """;
        assertThat(parse(YAML).identity()).matches("4:[a-f0-9]{64}").isEqualTo(parse(reordered).identity());
    }

    @Test
    void includesComparisonDefinitionsEvenWhenVersionStaysTheSame() {
        String hash = parse(YAML).identity();
        for (String modified : new String[] {
                YAML.replace("operation: order", "operation: invoice"),
                YAML.replace("schemaVersion: 1", "schemaVersion: 2"),
                YAML.replace("unit: KRW", "unit: cents"),
                YAML.replace("required: true", "required: false"),
                YAML.replace("mode: BOTH", "mode: VALUE"),
                YAML.replace("relativeTolerance: 0.20", "relativeTolerance: 0.30"),
                YAML.replace("absoluteToleranceNanos: 1000000", "absoluteToleranceNanos: 1000"),
                YAML.replace("id: price", "id: discount")
        }) {
            assertThat(parse(modified).identity()).startsWith("4:").isNotEqualTo(hash);
        }
        assertThat(parse(YAML.replace("version: 4", "version: 5")).identity()).startsWith("5:")
                .doesNotEndWith(hash.substring(2));
    }

    @Test
    void rejectsUnknownKeysDuplicateIdsUnsupportedModesAndTypes() {
        for (String invalid : new String[] {
                YAML.replace("version: 4", "version: 4\nversion: 4"),
                YAML.replace("id: timing", "id: price"),
                YAML.replace("id: code", "id: amount"),
                YAML.replace("mode: BOTH", "mode: OFF"),
                YAML.replace("mode: TIME", "mode: SOMETIMES"),
                YAML.replace("type: INT64", "type: DECIMAL"),
                YAML.replace("mode: TIME, type: NONE", "mode: TIME, type: INT64"),
                YAML.replace("unit: ns", "unit: ms"),
                YAML.replace("required: true", "required: \"true\""),
                YAML.replace("required: true", "requried: true"),
                YAML.replace("schemaVersion: 1", "schemaVersion: 0"),
                YAML.replace("relativeTolerance: 0.20", "relativeTolerance: .nan"),
                YAML.replace("absoluteToleranceNanos: 1000000", "absoluteToleranceNanos: -1"),
                YAML + "\n---\n{}"
        }) {
            assertThatIllegalArgumentException().isThrownBy(() -> parse(invalid)).withMessageStartingWith("Invalid shadow contract");
        }
    }

    @Test
    void validatesLocalRegistrationIndependentlyOfStepExecution() {
        var definition = parse(YAML);
        definition.validateRegistration(new RemoteContract("order", 1, Set.of("amount", "code"), Set.of("price", "timing")));
        assertThat(definition.definition().requiredSteps()).containsExactly("price");
        assertThatIllegalArgumentException().isThrownBy(() -> definition.validateRegistration(
                new RemoteContract("order", 1, Set.of("amount", "code"), Set.of("price"))));
    }

    private static ShadowContract parse(String yaml) {
        return ShadowContract.parse(yaml.getBytes(StandardCharsets.UTF_8));
    }
}
