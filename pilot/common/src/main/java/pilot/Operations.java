package pilot;

import pilot.Model.Quote;
import pilot.Model.Summary;

/** The seam where the application with Spring Shadow adds a comparison. */
public interface Operations {
    Summary summary(int customer);

    long total(int customer);

    long quote(Quote quote);
}
