package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.Name;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.yaml.snakeyaml.Yaml;

/** Pins every shadow.* property name, type and default. */
class SettingsContractTest {
    private static final Pattern DIRECT_READ = Pattern.compile(
            "\\$\\{(shadow[^}]+)}|\\.bind\\(\"(shadow[^\"]+)\"[^;]*?(?:\\.orElse\\(([^)]+)\\)|\\.isBound\\(\\)|\\.get\\(\\))");

    @Test
    void propertyNamesTypesAndDefaultsMatchTheContract() throws Exception {
        Contract.verify("settings.txt", settings());
    }

    @Test
    void derivedDefaultsMatchTheContract() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class))
                .run(context -> {
                    var settings = context.getBean(ShadowProperties.class).toSettings();
                    assertThat(settings.reportCapacity()).isEqualTo(Math.max(16, settings.queueCapacity()) + 65);
                    assertThat(context.getBean(RemoteProperties.class).remotePreparationTimeout()).isNull();
                });
    }

    /** Editors read this file for completion, types, defaults and descriptions. */
    @Test
    void metadataDescribesEverySettingWithItsDefault() throws Exception {
        var described = new TreeMap<String, Map<?, ?>>();
        String json = Files.readString(Path.of("src/main/resources/META-INF/spring-configuration-metadata.json"));
        for (Object item : (List<?>) new Yaml().<Map<String, Object>>load(json).get("properties")) {
            var property = (Map<?, ?>) item;
            assertThat((String) property.get("description")).as("%s", property.get("name")).isNotBlank();
            assertThat(described.put((String) property.get("name"), property)).isNull();
        }
        var expected = new TreeSet<String>();
        for (String line : settings()) {
            var setting = Pattern.compile("(shadow\\S+) (\\w+) = (.*)").matcher(line);
            var direct = Pattern.compile("read \\$\\{(\\S+):(\\S+)}|condition (\\S+\\.enabled) = true( or unset)?").matcher(line);
            if (setting.matches()) {
                String key = setting.group(1).replaceAll("(\\[]|\\.\\*).*", "");
                expected.add(key);
                assertThat(described).containsKey(key);
                if (!key.equals(setting.group(1)) || key.equals("shadow.enabled")) {
                    continue;
                }
                String type = (String) described.get(key).get("type");
                assertThat(type.substring(type.lastIndexOf('.') + 1).replaceAll(".*\\$", "").toLowerCase(Locale.ROOT))
                        .as(key).startsWith(setting.group(2).toLowerCase(Locale.ROOT));
                assertDefault(described.get(key), setting.group(3));
            } else if (direct.matches()) {
                String key = direct.group(1) == null ? direct.group(3) : direct.group(1);
                expected.add(key);
                assertThat(described).containsKey(key);
                assertDefault(described.get(key), direct.group(1) == null ? "" + (direct.group(4) != null) : direct.group(2));
            }
        }
        expected.addAll(List.of("shadow.diagnostics.enabled", "shadow.runtime-control.enabled"));
        assertThat(described.keySet()).isEqualTo(expected);
        assertThat(described.get("shadow.enabled").get("defaultValue")).as("depends on the entry point").isNull();
    }

    private static void assertDefault(Map<?, ?> property, String expected) {
        Object value = property.get("defaultValue");
        if (value instanceof Number number) {
            assertThat(number.doubleValue()).as("%s", property.get("name")).isEqualTo(Double.parseDouble(expected));
        } else {
            assertThat(value == null ? "(unset)" : value.toString()).as("%s", property.get("name")).isEqualTo(expected);
        }
    }

    static Collection<String> settings() throws Exception {
        var lines = new TreeSet<String>();
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(ConfigurationProperties.class));
        for (var candidate : scanner.findCandidateComponents("local.shadow")) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            describe(AnnotatedElementUtils.findMergedAnnotation(type, ConfigurationProperties.class).prefix(), type, lines);
        }
        directReads(lines);
        return lines;
    }

    private static void describe(String prefix, Class<?> type, Collection<String> lines) {
        for (Parameter parameter : bindingConstructor(type).getParameters()) {
            var name = parameter.getAnnotation(Name.class);
            String key = prefix + "." + (name == null ? kebab(parameter.getName()) : name.value());
            var value = parameter.getAnnotation(DefaultValue.class);
            describe(key, genericType(type, parameter), value == null ? null : value.value(), lines);
        }
    }

    private static void describe(String key, Type type, String[] value, Collection<String> lines) {
        if (type instanceof ParameterizedType generic) {
            var arguments = generic.getActualTypeArguments();
            if (generic.getRawType() == Map.class) {
                describe(key + ".*", arguments[1], value, lines);
            } else {
                describe(key + "[]", arguments[0], value, lines);
            }
        } else if (type instanceof Class<?> raw && raw.isRecord() && raw.getName().startsWith("local.shadow")) {
            describe(key, raw, lines);
        } else {
            String fallback = value != null && value.length > 0 ? String.join(",", value)
                    : type == boolean.class ? "false" : "(unset)";
            lines.add(key + " " + ((Class<?>) type).getSimpleName() + " = " + fallback);
        }
    }

    /** Constructor parameters of a record compiled by JDK 21 lose their generic types, its components do not. */
    private static Type genericType(Class<?> type, Parameter parameter) {
        return Arrays.stream(type.getRecordComponents()).filter(item -> item.getName().equals(parameter.getName())
                        && item.getType() == parameter.getType())
                .map(item -> item.getGenericType()).findFirst().orElseGet(parameter::getParameterizedType);
    }

    private static Constructor<?> bindingConstructor(Class<?> type) {
        var constructors = type.getDeclaredConstructors();
        return Arrays.stream(constructors).filter(item -> item.isAnnotationPresent(ConstructorBinding.class)).findFirst()
                .orElseGet(() -> {
                    var components = Arrays.stream(type.getRecordComponents()).map(item -> item.getType()).toList();
                    return Arrays.stream(constructors).filter(item -> List.of(item.getParameterTypes()).equals(components))
                            .findFirst().orElseThrow();
                });
    }

    /** Some switches are read before their configuration record exists. */
    private static void directReads(Collection<String> lines) throws Exception {
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
                var matcher = DIRECT_READ.matcher(Files.readString(file));
                while (matcher.find()) {
                    lines.add(matcher.group(1) != null ? "read ${" + matcher.group(1) + "}"
                            : "read " + matcher.group(2) + (matcher.group(3) == null ? "" : " or " + matcher.group(3)));
                }
            }
        }
        Path root = Path.of("target/classes");
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(path -> path.toString().endsWith("Configuration.class")).toList()) {
                String name = root.relativize(file).toString().replaceAll("\\.class$", "").replace(File.separatorChar, '.');
                Class<?> type = Class.forName(name, false, SettingsContractTest.class.getClassLoader());
                condition(type.getAnnotation(ConditionalOnProperty.class), lines);
                for (var method : type.getDeclaredMethods()) {
                    condition(method.getAnnotation(ConditionalOnProperty.class), lines);
                }
            }
        }
    }

    private static void condition(ConditionalOnProperty condition, Collection<String> lines) {
        if (condition != null && condition.prefix().startsWith("shadow")) {
            lines.add("condition " + condition.prefix() + "." + String.join(",", condition.name()) + " = "
                    + condition.havingValue() + (condition.matchIfMissing() ? " or unset" : ""));
        }
    }

    private static String kebab(String name) {
        return name.replaceAll("[A-Z]", "-$0").toLowerCase(Locale.ROOT);
    }
}
