package local.shadow.sample;

import java.time.Duration;

import local.shadow.Mode;
import local.shadow.ShadowStep;
import local.shadow.sample.OrderSample.Scenario;
import org.springframework.stereotype.Component;

@Component
public class OrderSteps {
    @ShadowStep(name = "discount", mode = Mode.BOTH)
    public int discount(Scenario scenario) {
        return discountFor(scenario);
    }

    @ShadowStep(name = "points", mode = Mode.BOTH)
    public int points(Scenario scenario) {
        return pointsFor(scenario);
    }

    @ShadowStep(name = "shipping", mode = Mode.BOTH)
    public int shipping(int price, Scenario scenario) {
        return shippingFor(price, scenario);
    }

    static int discountFor(Scenario scenario) {
        return switch (scenario) {
            case OFFSET, FINAL_MISMATCH -> 900;
            default -> 1_000;
        };
    }

    static int pointsFor(Scenario scenario) {
        return scenario == Scenario.OFFSET ? 600 : 500;
    }

    static int shippingFor(int price, Scenario scenario) {
        if (scenario == Scenario.SLOW_SHIPPING) {
            try {
                Thread.sleep(Duration.ofMillis(15));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
        return price >= 10_000 ? 0 : 2_500;
    }
}
