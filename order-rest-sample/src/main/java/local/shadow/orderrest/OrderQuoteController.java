package local.shadow.orderrest;

import java.util.function.ToLongFunction;

import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("!remote-target")
class OrderQuoteController {
    private static final Logger LOG = LoggerFactory.getLogger(OrderQuoteController.class);
    private final ToLongFunction<OrderQuoteRequest> calculation;

    OrderQuoteController(ToLongFunction<OrderQuoteRequest> calculation) {
        this.calculation = calculation;
    }

    @PostMapping("/orders/quote")
    Quote quote(@Valid @RequestBody OrderQuoteRequest input) {
        long payable = calculation.applyAsLong(input);
        LOG.info("quote-served");
        return new Quote(payable, "KRW");
    }

    record Quote(long payable, String currency) {
    }
}
