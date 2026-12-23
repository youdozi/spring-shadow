package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.TreeSet;

/** Compares a published contract with its checked-in listing. The observed listing stays in target/contract. */
final class Contract {
    private Contract() {
    }

    static void verify(String name, Collection<String> observed) throws IOException {
        var lines = new TreeSet<>(observed);
        Path output = Path.of("target/contract", name);
        Files.createDirectories(output.getParent());
        Files.write(output, lines);
        assertThat(lines).as("contract/%s, see target/contract/%s", name, name)
                .containsExactlyElementsOf(Files.readAllLines(Path.of("src/test/resources/contract", name)));
    }
}
