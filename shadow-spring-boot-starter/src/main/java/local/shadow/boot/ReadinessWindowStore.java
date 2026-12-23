package local.shadow.boot;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

interface ReadinessWindowStore {
    String CONFLICT = "conflict";

    void publish(String instance, long start, String data) throws IOException;

    String read(String instance, long start, boolean live) throws IOException;

    record LiveEvidence(String generation, Map<String, String> owners, Map<String, String> windows,
                        long leaseMillis) {
    }

    default LiveEvidence liveEvidence(Set<String> members, long start) throws IOException {
        var windows = new HashMap<String, String>();
        for (String member : members) {
            String data = read(member, start, true);
            if (data != null) {
                windows.put(member, data);
            }
        }
        return new LiveEvidence("", Map.of(), windows, Long.MAX_VALUE);
    }

    default boolean renew() throws IOException {
        return false;
    }

    default void expire(long before) throws IOException {
    }

    /** Gives up this process's membership. Another owner's membership stays untouched. */
    default void release() throws IOException {
    }

    final class Memory implements ReadinessWindowStore {
        private final Map<Long, String> windows = new HashMap<>();

        @Override
        public synchronized void publish(String instance, long start, String data) {
            windows.merge(start, data, (first, second) -> first.equals(second) ? first : CONFLICT);
        }

        @Override
        public synchronized String read(String instance, long start, boolean live) {
            return windows.get(start);
        }

        @Override
        public synchronized void expire(long before) {
            windows.keySet().removeIf(start -> start < before);
        }
    }

    final class FileHistory implements ReadinessWindowStore {
        private final Path root;
        private final String instance;

        FileHistory(Path directory, String cohort, String instance) {
            root = directory.resolve(cohort);
            this.instance = instance;
        }

        private Path path(String member, long start) {
            return root.resolve(member).resolve(start + ".window");
        }

        @Override
        public void publish(String member, long start, String data) throws IOException {
            Path target = path(member, start);
            Files.createDirectories(target.getParent());
            Path temporary = Files.createTempFile(target.getParent(), ".shadow-", ".tmp");
            try {
                Files.writeString(temporary, data);
                try {
                    Files.createLink(target, temporary);
                } catch (FileAlreadyExistsException duplicate) {
                    if (!data.equals(read(member, start, false))) {
                        Path conflict = target.resolveSibling(start + ".conflict");
                        try {
                            Files.createFile(conflict);
                        } catch (FileAlreadyExistsException alreadyMarked) {
                            // The window remains unavailable.
                        }
                    }
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }

        @Override
        public String read(String member, long start, boolean live) throws IOException {
            Path file = path(member, start);
            Path conflict = file.resolveSibling(start + ".conflict");
            try {
                if (Files.size(file) > ReadinessWindowCodec.MAX_SIZE) {
                    throw new IOException("Window exceeds the storage limit");
                }
                String data = Files.readString(file);
                return Files.exists(conflict) ? CONFLICT : data;
            } catch (NoSuchFileException missing) {
                return null;
            }
        }

        @Override
        public void expire(long before) throws IOException {
            Path directory = root.resolve(instance);
            if (!Files.isDirectory(directory)) {
                return;
            }
            try (var files = Files.newDirectoryStream(directory, "*.{window,conflict}")) {
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    try {
                        if (Long.parseLong(name.substring(0, name.indexOf('.'))) < before) {
                            Files.deleteIfExists(file);
                        }
                    } catch (NumberFormatException ignored) {
                        // Only files named by this store are eligible for expiration.
                    }
                }
            }
        }
    }

    interface RedisFactory {
        ReadinessWindowStore create(String cohort, String instance, Duration retention, Duration heartbeat);
    }
}
