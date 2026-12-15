package local.shadow.orderrest;

import local.shadow.Trace;

import static local.shadow.orderrest.OrderQuoteRequest.Membership.MEMBER;

final class OrderPricing {
    static final String OPERATION = "order-quote";
    private static final long FREE_SHIPPING_THRESHOLD = 50_000;
    private static final long SHIPPING_FEE = 3_000;

    private OrderPricing() {
    }

    static Long original(OrderQuoteRequest order, Trace trace) {
        long subtotal = order.unitPrice().longValue() * order.quantity();
        long discount = trace.step("member-discount", "order",
                () -> order.membership() == MEMBER ? subtotal / 10 : 0L);
        long shipping = trace.step("shipping", "order",
                () -> subtotal >= FREE_SHIPPING_THRESHOLD ? 0L : SHIPPING_FEE);
        return subtotal - discount + shipping;
    }

    static Long candidate(OrderQuoteRequest order, Trace trace) {
        long subtotal = order.unitPrice().longValue() * order.quantity();
        long discount = trace.step("member-discount", "order",
                () -> order.membership() == MEMBER ? subtotal / 10 : 0L);
        long discountedTotal = subtotal - discount;
        // Deliberate regression: the candidate tests the threshold after applying the discount.
        long shipping = trace.step("shipping", "order",
                () -> discountedTotal >= FREE_SHIPPING_THRESHOLD ? 0L : SHIPPING_FEE);
        return discountedTotal + shipping;
    }
}
