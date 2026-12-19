package local.shadow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;

import local.shadow.ComparisonRules.Applied;
import local.shadow.ComparisonRules.Kind;
import local.shadow.ComparisonRules.Rule;
import org.junit.jupiter.api.Test;

class ComparisonRulesTest {
    private record Quote(String token, long cents, Instant computedAt, int[] groups) {
    }

    @Test
    void exactPathsAndInclusiveTolerancesProduceOnlyRuleIdentities() throws Exception {
        var rules = new ComparisonRules(List.of(Rule.ignore("token"), Rule.numeric("cents", BigDecimal.TEN),
                Rule.time("computedAt", Duration.ofMillis(5)), Rule.unordered("groups")));
        var applied = new LinkedHashSet<Applied>();
        var baseline = new Quote("private-original", Long.MAX_VALUE, Instant.EPOCH, new int[]{1, 2, 2});
        var candidate = new Quote("private-candidate", Long.MAX_VALUE - 10, Instant.ofEpochMilli(5), new int[]{2, 1, 2});
        assertFalse(ValueComparator.DEEP_EQUALS.matches("quote", null, baseline, candidate));
        assertTrue(rules.matches("quote", null, baseline, candidate, applied::add));
        assertEquals(List.of(new Applied("token", Kind.IGNORE), new Applied("cents", Kind.NUMERIC_TOLERANCE),
                new Applied("computedAt", Kind.TIME_TOLERANCE), new Applied("groups", Kind.UNORDERED)), List.copyOf(applied));
        assertFalse(rules.matches("quote", null, baseline,
                new Quote(null, Long.MAX_VALUE - 11, Instant.ofEpochMilli(6), new int[]{2, 1, 1})));
        assertFalse(rules.matches("quote", null, baseline,
                new Quote(null, Long.MAX_VALUE, Instant.EPOCH, new int[]{1, 2})));
    }

    @Test
    void unorderedCollectionsKeepDuplicatesAndAllowOverlappingToleranceMatches() throws Exception {
        var rules = new ComparisonRules(List.of(Rule.unordered("$"), Rule.numeric("$[]", BigDecimal.ONE)));
        assertTrue(rules.matches("test", null, new int[]{1, 0}, List.of(0, 2)));
        assertFalse(rules.matches("test", null, List.of(1, 0, 0), List.of(0, 2, 2)));
        assertFalse(rules.matches("test", null, List.of(Double.NaN), List.of(0)));
        assertThrows(IllegalArgumentException.class, () -> rules.matches("test", null, new int[129], new int[129]));
    }

    @Test
    void malformedOrConflictingRulesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> Rule.ignore("$"));
        assertThrows(IllegalArgumentException.class, () -> Rule.ignore("orders[0].token"));
        assertThrows(IllegalArgumentException.class, () -> Rule.numeric("cents", BigDecimal.ONE.negate()));
        assertThrows(IllegalArgumentException.class, () -> new ComparisonRules(
                List.of(Rule.ignore("cents"), Rule.numeric("cents", BigDecimal.ONE))));
    }
}
