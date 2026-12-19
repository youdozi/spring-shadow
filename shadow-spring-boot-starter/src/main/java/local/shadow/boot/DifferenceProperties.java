package local.shadow.boot;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("shadow.differences")
record DifferenceProperties(List<String> valuePaths) {
    DifferenceProperties {
        valuePaths = valuePaths == null ? List.of() : List.copyOf(valuePaths);
        if (valuePaths.size() > 20 || valuePaths.stream().anyMatch(path -> path.length() > 120
                || !path.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*){0,3}"))) {
            throw new IllegalArgumentException("Configure shadow.differences.value-paths with up to 20 exact "
                    + "record paths, each at most four components and 120 characters, such as totals.shippingCents");
        }
    }
}
