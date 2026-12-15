package local.shadow.remote.source;

import local.shadow.Mode;
import local.shadow.ShadowStep;

public class SourceSteps {
    private final boolean alternate;

    SourceSteps(boolean alternate) {
        this.alternate = alternate;
    }

    @ShadowStep(name = "discount", mode = Mode.BOTH)
    public int discount(int price, SourceSample.Scenario scenario) {
        int amount = discountAmount(price, scenario);
        if (scenario.code >= 14) {
            System.out.printf("DEMO discount case=%d variant=%s amount=%d%n", scenario.code,
                    alternate ? "alternate" : "regular", amount);
        }
        return amount;
    }

    static int discountAmount(int price, SourceSample.Scenario scenario) {
        return price >= 5_000 || scenario == SourceSample.Scenario.RULE_BUG ? 1_000 : 750;
    }

    @ShadowStep(name = "discount", mode = Mode.BOTH)
    public int loyaltyCredit(int price) {
        return price >= 10_000 ? 1_000 : 500;
    }

    @ShadowStep(name = "points", mode = Mode.BOTH)
    public int points() {
        return 500;
    }

    @ShadowStep(name = "shipping", mode = Mode.BOTH)
    public int shipping(int price) {
        return price >= 10_000 ? 0 : 2_500;
    }

    @ShadowStep(name = "scenario", mode = Mode.TIME)
    public SourceSample.Scenario scenario(SourceSample.Scenario scenario) {
        return scenario;
    }
}
