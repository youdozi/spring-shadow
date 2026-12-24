package pilot;

import java.util.List;

public final class Model {
    private Model() {
    }

    public record Line(int orderId, String placedOn, long totalCents) {
    }

    public record Summary(int customerId, int tier, long totalCents, List<Line> recent) {
    }

    public record Quote(String requestId, int unitPrice, int quantity, boolean member) {
    }

    public static final class UnknownCustomer extends RuntimeException {
        public UnknownCustomer(int id) {
            super("customer " + id + " does not exist");
        }
    }
}
