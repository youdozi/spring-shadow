package local.shadow.orderrest;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonCreator;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

record OrderQuoteRequest(
        @NotNull @Min(1) @Max(1_000_000) Integer unitPrice,
        @NotNull @Min(1) @Max(100) Integer quantity,
        @NotNull Membership membership) {

    enum Membership {
        STANDARD, MEMBER;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        static Membership fromJson(String value) {
            return valueOf(value.trim());
        }
    }

    Map<String, Long> shadowFields() {
        return Map.of("unit-price", unitPrice.longValue(), "quantity", quantity.longValue(),
                "member", membership == Membership.MEMBER ? 1L : 0L);
    }

    static OrderQuoteRequest fromShadowFields(Map<String, Long> fields) {
        Membership membership = switch (Math.toIntExact(fields.get("member"))) {
            case 0 -> Membership.STANDARD;
            case 1 -> Membership.MEMBER;
            default -> throw new IllegalArgumentException("Invalid membership code");
        };
        return new OrderQuoteRequest(Math.toIntExact(fields.get("unit-price")),
                Math.toIntExact(fields.get("quantity")), membership);
    }
}
