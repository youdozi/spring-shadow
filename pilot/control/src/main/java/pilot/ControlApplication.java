package pilot;

import java.lang.management.ManagementFactory;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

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

    /** The CPU time of a candidate without Spring Shadow: two plain threads and a bounded queue. Off unless a setting asks for it. */
    @Component
    static class Background implements AutoCloseable {
        private final int cpuMillis;
        private final ThreadPoolExecutor threads = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.DiscardPolicy());

        Background(@Value("${pilot.background-cpu-millis:0}") int cpuMillis) {
            this.cpuMillis = cpuMillis;
        }

        <T> T after(T result) {
            if (cpuMillis > 0) {
                threads.execute(this::burn);
            }
            return result;
        }

        private void burn() {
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
