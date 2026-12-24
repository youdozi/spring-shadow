package pilot;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/** Separates the connection wait of request threads from the wait of candidate threads. */
@Configuration(proxyBeanMethods = false)
class TimedPool {
    @Bean
    static BeanPostProcessor timedDataSource(ObjectProvider<MeterRegistry> meters) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                return bean instanceof DataSource pool ? new Timed(pool, meters) : bean;
            }
        };
    }

    private static final class Timed extends DelegatingDataSource {
        private final ObjectProvider<MeterRegistry> meters;

        Timed(DataSource pool, ObjectProvider<MeterRegistry> meters) {
            super(pool);
            this.meters = meters;
        }

        @Override
        public Connection getConnection() throws SQLException {
            long start = System.nanoTime();
            String result = "failed";
            try {
                Connection connection = super.getConnection();
                result = "ok";
                return connection;
            } finally {
                String caller = Thread.currentThread().getName().startsWith("http-") ? "original" : "candidate";
                Timer.builder("pilot.connection.wait").tags("caller", caller, "result", result)
                        .minimumExpectedValue(Duration.ofNanos(10_000)).publishPercentileHistogram()
                        .register(meters.getObject())
                        .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            }
        }
    }
}
