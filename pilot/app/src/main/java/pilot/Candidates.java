package pilot;

import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.function.Supplier;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import pilot.Model.Line;
import pilot.Model.Quote;
import pilot.Model.Summary;

/** The improved code: one query for the whole summary. The settings make it slow, busy or wrong on purpose. */
@Component
public class Candidates implements AutoCloseable {
    /**
     * @param dbMillis      extra time in the database while holding a connection
     * @param cpuMillis     extra CPU time, spent without reacting to interrupts
     * @param ownPool       connections of a separate pool, or 0 to share the pool of the original
     * @param dbLimitMillis PostgreSQL statement_timeout of the candidate's transaction, or 0 for none
     * @param mismatchEvery customers whose number is a multiple of this get a wrong total, 0 for none
     * @param failEvery     customers whose number is a multiple of this make the candidate fail, 0 for none
     */
    @ConfigurationProperties("pilot.candidate")
    public record Settings(@DefaultValue("0") int dbMillis, @DefaultValue("0") int cpuMillis,
                           @DefaultValue("0") int ownPool, @DefaultValue("0") int dbLimitMillis,
                           @DefaultValue("0") int mismatchEvery, @DefaultValue("0") int failEvery) {
    }

    private final Settings settings;
    private final JdbcTemplate jdbc;
    private final HikariDataSource own;
    private final TransactionTemplate limited;
    private final Timer database;

    Candidates(Settings settings, JdbcTemplate shared, MeterRegistry meters, @Value("${spring.datasource.url}") String url,
               @Value("${spring.datasource.username}") String user) {
        this.settings = settings;
        if (settings.ownPool() == 0) {
            own = null;
            jdbc = shared;
        } else {
            own = new HikariDataSource();
            own.setJdbcUrl(url);
            own.setUsername(user);
            own.setMaximumPoolSize(settings.ownPool());
            own.setConnectionTimeout(1000);
            own.setPoolName("candidate");
            own.setReadOnly(true);
            jdbc = new JdbcTemplate(own);
        }
        limited = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        // Covers the wait for a connection as well as the time the candidate keeps it.
        database = Timer.builder("pilot.candidate.database").register(meters);
    }

    public Summary summary(int customer) {
        return database(() -> load(customer));
    }

    /** SET LOCAL ends with the transaction, so the limit never reaches an original that uses the connection later. */
    private <T> T database(Supplier<T> work) {
        return database.record(() -> settings.dbLimitMillis() == 0 ? work.get() : limited.execute(transaction -> {
            jdbc.execute("set local statement_timeout = " + settings.dbLimitMillis());
            return work.get();
        }));
    }

    private Summary load(int customer) {
        Verdicts.customer(customer);
        burden(customer);
        String sql = """
                select c.tier, r.id, r.placed_on::text as day, sum(l.quantity::bigint * l.unit_cents) as cents
                from customer c
                left join lateral (select id, placed_on from orders where customer_id = c.id
                                   order by placed_on desc, id desc limit 10) r on true
                left join order_line l on l.order_id = r.id
                where c.id = ? group by c.tier, r.id, r.placed_on order by r.placed_on desc, r.id desc""";
        int[] tier = new int[1];
        List<Line> recent = jdbc.query(sql, (row, n) -> {
            tier[0] = row.getInt("tier");
            return new Line(row.getInt("id"), row.getString("day"), row.getLong("cents"));
        }, customer);
        long total = recent.stream().mapToLong(Line::totalCents).sum();
        boolean wrong = settings.mismatchEvery() > 0 && customer % settings.mismatchEvery() == 0;
        return new Summary(customer, tier[0], wrong ? total + 1 : total, List.copyOf(recent));
    }

    public long total(int customer) {
        return summary(customer).totalCents();
    }

    /** Computes only. The original alone writes. */
    public long quote(Quote quote) {
        Verdicts.customer(null);
        if (settings.dbMillis() > 0) {
            database(() -> {
                burden(1);
                return null;
            });
        } else {
            burden(1);
        }
        long subtotal = (long) quote.unitPrice() * quote.quantity();
        long discount = quote.member() ? Math.floorDiv(subtotal, 10) : 0;
        return subtotal - discount + (subtotal < 50_000 ? 3_000 : 0);
    }

    private void burden(int customer) {
        if (settings.failEvery() > 0 && customer % settings.failEvery() == 0) {
            throw new IllegalStateException("deliberate candidate failure");
        }
        if (settings.dbMillis() > 0) {
            jdbc.query("select pg_sleep(?)", row -> { }, settings.dbMillis() / 1000.0);
        }
        if (settings.cpuMillis() > 0) {
            var clock = ManagementFactory.getThreadMXBean();
            long end = clock.getCurrentThreadCpuTime() + settings.cpuMillis() * 1_000_000L;
            while (clock.getCurrentThreadCpuTime() < end) {
                Thread.onSpinWait();
            }
        }
    }

    @Override
    public void close() {
        if (own != null) {
            own.close();
        }
    }
}
