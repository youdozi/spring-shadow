package local.shadow.boot;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("shadow.differences")
record DifferenceProperties(List<String> valuePaths, List<String> maskedPaths) {
    DifferenceProperties {
        valuePaths = validate(valuePaths, "value-paths");
        maskedPaths = validate(maskedPaths, "masked-paths");
    }

    private static List<String> validate(List<String> paths, String property) {
        List<String> result = paths == null ? List.of() : List.copyOf(paths);
        if (result.size() > 20 || result.stream().anyMatch(path -> path.length() > 120
                || !path.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*){0,3}"))) {
            throw new IllegalArgumentException("Configure shadow.differences." + property + " with up to 20 exact "
                    + "record paths, each at most four components and 120 characters, such as totals.shippingCents");
        }
        return result;
    }
}
