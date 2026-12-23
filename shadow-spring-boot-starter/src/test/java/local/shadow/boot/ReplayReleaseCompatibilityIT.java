package local.shadow.boot;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import local.shadow.Shadow;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static local.shadow.boot.ExternalReplayIntegrationTest.testClasspath;
import static org.assertj.core.api.Assertions.assertThat;

class ReplayReleaseCompatibilityIT {
    private static final String RELEASE = System.getProperty("shadow.replay.release.version", "0.1.3");

    @TempDir Path output;

    @ParameterizedTest(name = "replay v{0}, published SOURCE={1}")
    @CsvSource({ "1,true", "1,false", "2,true", "2,false", "3,true", "3,false", "4,true", "4,false" })
    void mixedReleasePeersKeepReplayAndOriginalSemantics(int version, boolean publishedSource) throws Exception {
        assertThat(Runtime.version().feature()).isEqualTo(21);
        String current = testClasspath();
        String published = publishedClasspath(current);
        String source = publishedSource ? published : current;
        String target = publishedSource ? current : published;
        System.out.printf("REPLAY RELEASE wire=v%d SOURCE=%s TARGET=%s JDK=%s%n", version,
                publishedSource ? "Central-" + RELEASE : "current",
                publishedSource ? "current" : "Central-" + RELEASE, Runtime.version());

        switch (version) {
            case 1 -> {
                var fixture = new ExternalReplayIntegrationTest();
                fixture.output = output;
                fixture.verifyRemoteOrders(source, target, "RELEASE");
            }
            case 2 -> {
                var fixture = new ExternalJsonReplayTest();
                fixture.output = output;
                fixture.verifyRemoteOrders(source, target, !publishedSource);
            }
            case 3 -> {
                var fixture = new NestedJsonReplayTest();
                fixture.output = output;
                fixture.verifyRemoteOrders(source, target);
            }
            case 4 -> {
                var fixture = new ExtendedJsonReplayTest();
                fixture.output = output;
                fixture.verifyRemoteOrders(source, target);
            }
            default -> throw new AssertionError("Unexpected replay wire version " + version);
        }
    }

    private static String publishedClasspath(String current) throws Exception {
        Path core = Path.of(Shadow.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        Path starter = Path.of(RemoteWire.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        Path release = Path.of(System.getProperty("shadow.replay.release.directory")).toRealPath();
        List<String> entries = new ArrayList<>();
        for (String entry : current.split(Pattern.quote(File.pathSeparator))) {
            Path path = Path.of(entry).toRealPath();
            if (path.equals(core)) {
                path = release.resolve("shadow-core-" + RELEASE + ".jar").toRealPath();
            } else if (path.equals(starter)) {
                path = release.resolve("shadow-spring-boot-starter-" + RELEASE + ".jar").toRealPath();
            }
            entries.add(path.toString());
        }
        assertThat(entries).containsOnlyOnce(release.resolve("shadow-core-" + RELEASE + ".jar").toString(),
                release.resolve("shadow-spring-boot-starter-" + RELEASE + ".jar").toString())
                .doesNotContain(core.toString(), starter.toString());
        return String.join(File.pathSeparator, entries);
    }
}
