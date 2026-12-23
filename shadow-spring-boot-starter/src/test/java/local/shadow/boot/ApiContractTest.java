package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Executable;
import java.lang.reflect.Modifier;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import local.shadow.Internal;
import local.shadow.Shadow;
import org.junit.jupiter.api.Test;

/**
 * Every public type is listed as supported or internal, so a new one needs a decision. An internal type or member has
 * the {@link Internal} marker. Only the names of the auto-configuration classes are supported.
 */
class ApiContractTest {
    @Test
    void everyPublicTypeIsClassified() throws Exception {
        var lines = new TreeSet<String>();
        for (Class<?> anchor : new Class<?>[] {Shadow.class, ShadowAutoConfiguration.class}) {
            Path source = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (Files.isDirectory(source)) {
                describe(source, lines);
            } else {
                try (var archive = FileSystems.newFileSystem(source)) {
                    describe(archive.getPath("/"), lines);
                }
            }
        }
        assertThat(lines).hasSizeGreaterThan(100);
        Contract.verify("api.txt", lines);
    }

    private static void describe(Path root, Collection<String> lines) throws IOException, ClassNotFoundException {
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                String name = root.relativize(file).toString().replaceAll("\\.class$", "").replaceAll("[/\\\\]", ".");
                if (name.endsWith("-info")) {
                    continue;
                }
                Class<?> type = Class.forName(name, false, ApiContractTest.class.getClassLoader());
                if (!accessible(type)) {
                    continue;
                }
                boolean internal = type.isAnnotationPresent(Internal.class);
                lines.add((internal ? "internal " : "supported ") + type.getCanonicalName());
                if (!internal) {
                    Stream.<Executable>concat(Arrays.stream(type.getDeclaredConstructors()),
                                    Arrays.stream(type.getDeclaredMethods()))
                            .filter(member -> member.isAnnotationPresent(Internal.class))
                            .forEach(member -> lines.add("internal member " + signature(type, member)));
                }
            }
        }
    }

    private static boolean accessible(Class<?> type) {
        for (Class<?> level = type; level != null; level = level.getEnclosingClass()) {
            if (!Modifier.isPublic(level.getModifiers()) || level.isAnonymousClass() || level.isLocalClass()) {
                return false;
            }
        }
        return true;
    }

    private static String signature(Class<?> type, Executable member) {
        String name = member.getName().equals(type.getName()) ? "new" : member.getName();
        return type.getCanonicalName() + "#" + name + Arrays.stream(member.getParameterTypes())
                .map(Class::getSimpleName).collect(Collectors.joining(",", "(", ")"));
    }
}
