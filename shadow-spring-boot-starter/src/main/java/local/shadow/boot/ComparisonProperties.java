package local.shadow.boot;

import java.util.List;

import local.shadow.ComparisonRules;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("shadow.comparison")
record ComparisonProperties(List<ComparisonRules.Rule> rules) {
    ComparisonProperties {
        rules = rules == null ? List.of() : List.copyOf(rules);
    }

    ComparisonRules comparator() {
        return rules.isEmpty() ? ComparisonRules.NONE : new ComparisonRules(rules);
    }
}
