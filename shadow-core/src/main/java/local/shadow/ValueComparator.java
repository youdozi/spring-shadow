package local.shadow;

import java.util.List;
import java.util.Objects;

@FunctionalInterface
public interface ValueComparator {
    ValueComparator DEEP_EQUALS = (operation, key, baseline, candidate) -> Objects.deepEquals(baseline, candidate);

    boolean matches(String operation, Report.Key key, Object baseline, Object candidate) throws Exception;

    /** Optional, sanitized field details for a final value mismatch. */
    default List<Report.FieldChange> differences(String operation, Object baseline, Object candidate) {
        return List.of();
    }
}
