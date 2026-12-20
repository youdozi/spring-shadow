package local.shadow.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import local.shadow.ComparisonWindows.Count;
import local.shadow.ComparisonWindows.Evidence;
import local.shadow.ComparisonWindows.Window;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReadinessWindowStoreTest {
    @TempDir
    Path directory;

    @Test
    void fileHistorySurvivesAProcessRestartDeduplicatesAndExpires() throws Exception {
        var store = new ReadinessWindowStore.FileHistory(directory, "deployment", "one");
        var data = new Evidence(Map.of(Count.OPPORTUNITIES, 1L, Count.MATCH, 1L), Map.of(20, 1L), Map.of(22, 1L),
                List.of(1L, 0L, 0L, 0L), List.of(1L, 0L, 0L, 0L));
        var window = new Window(10_000, true, Map.of("quote", data));
        String encoded = ReadinessWindowCodec.encode(window);
        store.publish("one", window.start(), encoded);
        var restarted = new ReadinessWindowStore.FileHistory(directory, "deployment", "one");
        restarted.publish("one", window.start(), encoded);
        assertEquals(window, ReadinessWindowCodec.decode(restarted.read("one", window.start(), false)));
        restarted.publish("one", window.start(), ReadinessWindowCodec.encode(new Window(window.start(), false,
                window.operations())));
        assertEquals(ReadinessWindowStore.CONFLICT, store.read("one", window.start(), false));
        restarted.expire(11_000);
        assertNull(store.read("one", window.start(), false));
    }
}
