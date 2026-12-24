package pilot;

import java.util.ArrayList;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import pilot.Model.Line;
import pilot.Model.Quote;
import pilot.Model.Summary;
import pilot.Model.UnknownCustomer;

/** The code in production: one query per order. */
@Component
public class Originals {
    private final JdbcTemplate jdbc;

    Originals(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Summary summary(int customer) {
        var tier = jdbc.queryForList("select tier from customer where id = ?", Integer.class, customer);
        if (tier.isEmpty()) {
            throw new UnknownCustomer(customer);
        }
        var recent = new ArrayList<Line>();
        for (var order : jdbc.queryForList(
                "select id, placed_on::text as day from orders where customer_id = ? order by placed_on desc, id desc limit 10",
                customer)) {
            int id = ((Number) order.get("id")).intValue();
            Long cents = jdbc.queryForObject("select sum(quantity::bigint * unit_cents) from order_line where order_id = ?",
                    Long.class, id);
            recent.add(new Line(id, (String) order.get("day"), cents));
        }
        long total = recent.stream().mapToLong(Line::totalCents).sum();
        return new Summary(customer, tier.get(0), total, java.util.List.copyOf(recent));
    }

    public long total(int customer) {
        return summary(customer).totalCents();
    }

    /** Writes one row, so a second run of the original is visible in the database. */
    public long quote(Quote quote) {
        long subtotal = (long) quote.unitPrice() * quote.quantity();
        long payable = subtotal - (quote.member() ? subtotal / 10 : 0) + (subtotal >= 50_000 ? 0 : 3_000);
        jdbc.update("insert into saved_quote values (?, ?)", quote.requestId(), payable);
        return payable;
    }
}
