package pilot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import pilot.Model.Quote;
import pilot.Model.Summary;

@SpringBootApplication
public class ControlApplication {
    public static void main(String[] args) {
        SpringApplication.run(ControlApplication.class, args);
    }

    @Bean
    Operations operations(Originals originals, Background background) {
        return new Operations() {
            @Override
            public Summary summary(int customer) {
                return background.after(originals.summary(customer));
            }

            @Override
            public long total(int customer) {
                return background.after(originals.total(customer));
            }

            @Override
            public long quote(Quote quote) {
                return background.after(originals.quote(quote));
            }
        };
    }

    @RestController
    static class Burner {
        @GetMapping("/pilot/burn")
        String burn(@RequestParam int millis) {
            Background.burn(millis);
            return "done";
        }
    }

    /** The CPU time of a candidate without Spring Shadow: two plain threads and a bounded queue. Off unless a setting asks for it. */
    @Component
    static class Background implements AutoCloseable {
        private final int cpuMillis;
        private final ThreadPoolExecutor threads = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.DiscardPolicy());

        private final HttpRequest remote;
        private final HttpClient client = HttpClient.newHttpClient();

        Background(@Value("${pilot.background-cpu-millis:0}") int cpuMillis, @Value("${pilot.background-url:}") String url) {
            this.cpuMillis = cpuMillis;
            remote = url.isEmpty() ? null : HttpRequest.newBuilder(URI.create(url)).build();
        }

        /** Sends the work to another process instead, as REMOTE does. */
        private void send() {
            try {
                client.send(remote, HttpResponse.BodyHandlers.discarding());
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        <T> T after(T result) {
            if (remote != null) {
                threads.execute(this::send);
            } else if (cpuMillis > 0) {
                threads.execute(() -> burn(cpuMillis));
            }
            return result;
        }

        static void burn(int cpuMillis) {
            var clock = ManagementFactory.getThreadMXBean();
            long end = clock.getCurrentThreadCpuTime() + cpuMillis * 1_000_000L;
            while (clock.getCurrentThreadCpuTime() < end) {
                Thread.onSpinWait();
            }
        }

        @Override
        public void close() {
            threads.shutdownNow();
        }
    }
}
