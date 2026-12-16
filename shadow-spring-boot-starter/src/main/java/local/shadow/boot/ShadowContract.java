package local.shadow.boot;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import local.shadow.Mode;
import local.shadow.Policy;
import local.shadow.RemoteTrace;
import local.shadow.RemoteTrace.MethodBinding;
import local.shadow.Shadow.StepRecorder;
import local.shadow.boot.RemoteProperties.Role;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.HierarchicalBeanFactory;
import org.springframework.core.io.ResourceLoader;
import org.springframework.util.ClassUtils;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

final class ShadowContract {
    static final String HEADER = "Shadow-Contract";
    private static final int MAX_BYTES = 65_536;

    private final String operation;
    private final int schemaVersion;
    private final Set<String> inputFields;
    private final RemoteTrace.Definition definition;
    private final Map<Role, Map<String, Binding>> bindings;
    private final boolean beanBindings;
    private final String identity;

    private ShadowContract(String operation, int version, int schemaVersion, Map<String, String> inputs,
                           Observation result, Map<String, Step> steps, long nanos, double relative,
                           Map<Role, Map<String, Binding>> bindings) {
        this.operation = operation;
        this.schemaVersion = schemaVersion;
        inputFields = Set.copyOf(inputs.keySet());
        this.bindings = bindings;
        beanBindings = bindings.values().stream().flatMap(role -> role.values().stream())
                .anyMatch(binding -> binding.beanName() != null);
        Map<String, Policy> policies = new HashMap<>();
        Set<String> required = new HashSet<>();
        steps.forEach((id, step) -> {
            policies.put(id, new Policy(step.observation().mode(), Duration.ofNanos(nanos), relative));
            if (step.required()) {
                required.add(id);
            }
        });
        definition = new RemoteTrace.Definition(new Policy(result.mode(), Duration.ofNanos(nanos), relative),
                policies, required);
        identity = version + ":" + fingerprint(version, inputs, result, steps, nanos, relative);
    }

    static ShadowContract load(String location, ResourceLoader resources) {
        if (location == null) {
            return null;
        }
        try (InputStream input = open(location, resources)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw invalid("file size");
            }
            return parse(bytes);
        } catch (IOException failure) {
            throw invalid("file could not be read");
        }
    }

    private static InputStream open(String location, ResourceLoader resources) throws IOException {
        if (location.startsWith("classpath:")) {
            return resources.getResource(location).getInputStream();
        }
        if (location.startsWith("file:") && location.length() > "file:".length()) {
            return Files.newInputStream(Path.of(location.substring("file:".length())));
        }
        throw invalid("use a file: or classpath: location");
    }

    static ShadowContract parse(byte[] bytes) {
        LoaderOptions loader = new LoaderOptions();
        loader.setAllowDuplicateKeys(false);
        loader.setMaxAliasesForCollections(0);
        loader.setNestingDepthLimit(12);
        loader.setCodePointLimit(MAX_BYTES);
        DumperOptions dumper = new DumperOptions();
        Object document;
        try {
            document = new Yaml(new SafeConstructor(loader), new Representer(dumper), dumper, loader)
                    .load(new ByteArrayInputStream(bytes));
        } catch (RuntimeException invalid) {
            throw invalid("malformed YAML or duplicate mapping keys");
        }
        var root = document instanceof Map<?, ?> map && map.containsKey("methodBindings")
                ? fields(document, "operation", "version", "schemaVersion", "absoluteToleranceNanos",
                        "relativeTolerance", "inputs", "final", "steps", "methodBindings")
                : fields(document, "operation", "version", "schemaVersion", "absoluteToleranceNanos",
                        "relativeTolerance", "inputs", "final", "steps");
        String operation = identifier(root.get("operation"));
        int version = positiveInt(root.get("version"));
        int schemaVersion = positiveInt(root.get("schemaVersion"));
        long nanos = integer(root.get("absoluteToleranceNanos"));
        if (!(root.get("relativeTolerance") instanceof Number relative) || nanos < 0
                || !Double.isFinite(relative.doubleValue()) || relative.doubleValue() < 0) {
            throw invalid("invalid timing tolerance");
        }
        double ratio = relative.doubleValue() == 0 ? 0 : relative.doubleValue();
        Map<String, String> inputs = new TreeMap<>();
        for (Object raw : list(root.get("inputs"))) {
            var field = fields(raw, "id", "type", "unit");
            if (!"INT64".equals(field.get("type"))) {
                throw invalid("input type must be INT64");
            }
            if (inputs.putIfAbsent(identifier(field.get("id")), identifier(field.get("unit"))) != null) {
                throw invalid("duplicate input ID");
            }
        }
        Map<String, Step> steps = new TreeMap<>();
        for (Object raw : list(root.get("steps"))) {
            var step = fields(raw, "id", "required", "mode", "type", "unit");
            if (!(step.get("required") instanceof Boolean required)) {
                throw invalid("required must be boolean");
            }
            if (steps.putIfAbsent(identifier(step.get("id")), new Step(required, observation(step))) != null) {
                throw invalid("duplicate step ID");
            }
        }
        return new ShadowContract(operation, version, schemaVersion, inputs,
                observation(fields(root.get("final"), "mode", "type", "unit")), steps, nanos, ratio,
                root.containsKey("methodBindings") ? parseBindings(root.get("methodBindings"), steps.keySet()) : Map.of());
    }

    private static Map<Role, Map<String, Binding>> parseBindings(Object value, Set<String> steps) {
        Map<?, ?> roles = fields(value, "SOURCE", "TARGET");
        Map<Role, Map<String, Binding>> bindings = new EnumMap<>(Role.class);
        for (Role role : Role.values()) {
            Map<String, Binding> registered = new TreeMap<>();
            for (Object item : list(roles.get(role.name()))) {
                Map<?, ?> entry = item instanceof Map<?, ?> map && map.containsKey("beanName")
                        ? fields(item, "id", "class", "method", "parameters", "beanName")
                        : fields(item, "id", "class", "method", "parameters");
                String id = identifier(entry.get("id"));
                Binding binding = new Binding(javaName(entry.get("class")), javaName(entry.get("method")),
                        list(entry.get("parameters")).stream().map(ShadowContract::javaName).toList(),
                        entry.containsKey("beanName") ? beanName(entry.get("beanName")) : null);
                if (!steps.contains(id) || registered.putIfAbsent(id, binding) != null) {
                    throw invalid("unknown or duplicate method binding ID for " + role);
                }
            }
            if (registered.isEmpty() || !registered.keySet().equals(steps)) {
                throw invalid("missing method binding for " + role);
            }
            bindings.put(role, registered);
        }
        return bindings;
    }

    private static String beanName(Object value) {
        if (!(value instanceof String name) || name.isBlank() || name.length() > 256 || !name.equals(name.strip())
                || name.startsWith("&") || name.chars().anyMatch(Character::isISOControl)) {
            throw invalid("invalid Spring bean name in method binding");
        }
        return name;
    }

    private static String javaName(Object value) {
        if (!(value instanceof String name) || name.length() > 512
                || !name.matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*"
                        + "(?:\\.[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*)*(?:\\[\\])*")) {
            throw invalid("invalid Java name in method binding");
        }
        return name;
    }

    private static Map<?, ?> fields(Object value, String... keys) {
        if (!(value instanceof Map<?, ?> map) || !map.keySet().equals(Set.of(keys))) {
            throw invalid("unexpected or missing fields");
        }
        return map;
    }

    private static List<?> list(Object value) {
        if (!(value instanceof List<?> list)) {
            throw invalid("expected a list");
        }
        return list;
    }

    private static String identifier(Object value) {
        if (!(value instanceof String text) || !RemoteContract.identifier(text)) {
            throw invalid("invalid ID or unit");
        }
        return text;
    }

    private static long integer(Object value) {
        if (value instanceof Integer number) {
            return number.longValue();
        }
        if (value instanceof Long number) {
            return number;
        }
        throw invalid("expected an integer");
    }

    private static int positiveInt(Object value) {
        if (!(value instanceof Integer number) || number < 1) {
            throw invalid("version must be a positive 32-bit integer");
        }
        return number;
    }

    private static Observation observation(Map<?, ?> fields) {
        if (!(fields.get("mode") instanceof String name)) {
            throw invalid("mode must be VALUE, TIME or BOTH");
        }
        Mode mode = switch (name) {
            case "VALUE" -> Mode.VALUE;
            case "TIME" -> Mode.TIME;
            case "BOTH" -> Mode.BOTH;
            default -> throw invalid("mode must be VALUE, TIME or BOTH");
        };
        String unit = identifier(fields.get("unit"));
        String type = mode.valueEnabled() ? "INT64" : "NONE";
        if (!type.equals(fields.get("type")) || (!mode.valueEnabled() && !"ns".equals(unit))) {
            throw invalid("invalid observation type or time-only unit");
        }
        return new Observation(mode, type, unit);
    }

    private String fingerprint(int version, Map<String, String> inputs, Observation result,
                               Map<String, Step> steps, long nanos, double relative) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream canonical = new DataOutputStream(bytes)) {
            canonical.writeUTF("shadow-contract-v1");
            canonical.writeUTF(operation);
            canonical.writeInt(version);
            canonical.writeInt(schemaVersion);
            canonical.writeLong(nanos);
            canonical.writeDouble(relative);
            canonical.writeInt(inputs.size());
            for (var input : inputs.entrySet()) {
                canonical.writeUTF(input.getKey());
                canonical.writeUTF("INT64");
                canonical.writeUTF(input.getValue());
            }
            result.writeTo(canonical);
            canonical.writeInt(steps.size());
            for (var step : steps.entrySet()) {
                canonical.writeUTF(step.getKey());
                canonical.writeBoolean(step.getValue().required());
                step.getValue().observation().writeTo(canonical);
            }
            if (hasBindings()) {
                canonical.writeUTF("shadow-method-bindings-v1");
                for (Role role : Role.values()) {
                    canonical.writeUTF(role.name());
                    for (var entry : bindings.get(role).entrySet()) {
                        canonical.writeUTF(entry.getKey());
                        entry.getValue().writeTo(canonical);
                    }
                }
            }
            if (hasBeanBindings()) {
                canonical.writeUTF("shadow-bean-bindings-v1");
                for (Role role : Role.values()) {
                    canonical.writeUTF(role.name());
                    for (Binding binding : bindings.get(role).values()) {
                        canonical.writeUTF(binding.beanName() == null ? "" : binding.beanName());
                    }
                }
            }
            canonical.flush();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Could not fingerprint shadow contract", failure);
        }
    }

    RemoteContract remoteContract() {
        return new RemoteContract(operation, schemaVersion, inputFields, definition.steps().keySet());
    }

    void validateRegistration(RemoteContract contract) {
        if (!operation.equals(contract.operation()) || schemaVersion != contract.schemaVersion()
                || !inputFields.equals(contract.inputFields()) || !definition.steps().keySet().equals(contract.steps())) {
            throw invalid("operation registration differs from local contract");
        }
    }

    String operation() {
        return operation;
    }

    RemoteTrace.Definition definition() {
        return definition;
    }

    boolean hasBindings() {
        return !bindings.isEmpty();
    }

    boolean hasBeanBindings() {
        return beanBindings;
    }

    RemoteTrace.Definition definition(Role role, ClassLoader loader, StepRecorder recorder) {
        return definition(role, loader, recorder, null);
    }

    RemoteTrace.Definition definition(Role role, ClassLoader loader, StepRecorder recorder,
                                      HierarchicalBeanFactory beans) {
        if (!hasBindings()) {
            return definition;
        }
        Map<String, MethodBinding> resolved = new HashMap<>();
        Set<MethodBinding> methods = new HashSet<>();
        bindings.get(role).forEach((id, binding) -> {
            MethodBinding method = binding.resolve(role, id, loader);
            if (!methods.add(method)) {
                throw invalid("duplicate method registration for " + role);
            }
            MethodBinding registered = binding.beanName() == null ? method
                    : bindBean(beans, binding.beanName(), recorder, method, role + "/" + id);
            resolved.put(id, registered);
        });
        return new RemoteTrace.Definition(definition.finalPolicy(), definition.steps(),
                definition.requiredSteps(), resolved, recorder);
    }

    private static MethodBinding bindBean(HierarchicalBeanFactory beans, String name, StepRecorder recorder,
                                          MethodBinding method, String scope) {
        Object proxy;
        try {
            if (beans == null || !beans.containsLocalBean(name)) {
                throw invalid("Spring bean does not exist for " + scope);
            }
            if (!beans.isSingleton(name)) {
                throw invalid("Spring bean must be a singleton for " + scope);
            }
            proxy = beans.getBean(name);
        } catch (BeansException failure) {
            throw invalid("could not resolve Spring bean for " + scope);
        }
        Object target = ShadowStepAdvisor.singletonTarget(proxy);
        Class<?> targetClass = target == null ? AopUtils.getTargetClass(proxy) : target.getClass();
        if (ClassUtils.getUserClass(targetClass) != method.targetClass()) {
            throw invalid("Spring bean type differs from method binding for " + scope);
        }
        if (target == null || !(proxy instanceof Advised advised)
                || Arrays.stream(advised.getAdvisors()).noneMatch(advisor ->
                        advisor instanceof ShadowStepAdvisor stepAdvisor && stepAdvisor.recorder() == recorder)
                || (AopUtils.isCglibProxy(proxy) && Modifier.isFinal(method.method().getModifiers()))) {
            throw invalid("Spring bean identity cannot be verified for " + scope);
        }
        try {
            AopUtils.selectInvocableMethod(method.method(), proxy.getClass());
        } catch (IllegalStateException failure) {
            throw invalid("Spring bean method is not accessible through the proxy for " + scope);
        }
        return new MethodBinding(method.targetClass(), method.method(), proxy);
    }

    String identity() {
        return identity;
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid shadow contract: " + reason);
    }

    private record Observation(Mode mode, String type, String unit) {
        void writeTo(DataOutputStream output) throws IOException {
            output.writeUTF(mode.name());
            output.writeUTF(type);
            output.writeUTF(unit);
        }
    }

    private record Step(boolean required, Observation observation) {
    }

    private record Binding(String className, String methodName, List<String> parameters, String beanName) {
        MethodBinding resolve(Role role, String id, ClassLoader loader) {
            try {
                Class<?> type = ClassUtils.forName(className, loader);
                Class<?>[] signature = new Class<?>[parameters.size()];
                for (int index = 0; index < signature.length; index++) {
                    signature[index] = ClassUtils.forName(parameters.get(index), loader);
                }
                Method method = AopUtils.getMostSpecificMethod(type.getMethod(methodName, signature), type);
                if (!Modifier.isAbstract(type.getModifiers()) && !type.isInterface()
                        && !Modifier.isStatic(method.getModifiers()) && !Modifier.isAbstract(method.getModifiers())
                        && !method.isSynthetic() && List.of(method.getParameterTypes()).equals(List.of(signature))) {
                    return new MethodBinding(type, method);
                }
            } catch (ReflectiveOperationException | LinkageError invalid) {
                throw invalid("unresolvable method binding for " + role + "/" + id);
            }
            throw invalid("invalid implementation method for " + role + "/" + id);
        }

        void writeTo(DataOutputStream output) throws IOException {
            output.writeUTF(className);
            output.writeUTF(methodName);
            output.writeInt(parameters.size());
            for (String parameter : parameters) {
                output.writeUTF(parameter);
            }
        }
    }
}
