package local.shadow.remote.tobe;

import java.time.Duration;

import local.shadow.Mode;
import local.shadow.ShadowStep;

public class TargetSteps {
    private final boolean alternate;

    TargetSteps(boolean alternate) {
        this.alternate = alternate;
    }

    @ShadowStep(name = "discount", mode = Mode.BOTH)
    public int promotionAmount(long scenario, int price) {
        int amount = discountAmount(scenario, price);
        if (scenario >= 14) {
            System.out.printf("DEMO discount case=%d variant=%s amount=%d%n", scenario,
                    alternate ? "alternate" : "regular", amount);
        }
        return amount;
    }

    static int discountAmount(long scenario, int price) {
        if (scenario == 1 || scenario == 3) {
            return 900;
        }
        return price < 5_000 && scenario != 13 ? 750 : 1_000;
    }

    @ShadowStep(name = "discount", mode = Mode.BOTH)
    public int rewardDeduction(int price) {
        return price < 10_000 ? 500 : 1_000;
    }

    @ShadowStep(name = "points", mode = Mode.BOTH)
    public int points(long scenario) {
        return scenario == 1 ? 600 : 500;
    }

    @ShadowStep(name = "shipping", mode = Mode.BOTH)
    public int shipping(int price, long scenario) throws InterruptedException {
        if (scenario == 2) {
            Thread.sleep(Duration.ofMillis(15));
        }
        return price >= 10_000 ? 0 : 2_500;
    }

    @ShadowStep(name = "scenario", mode = Mode.TIME)
    public String scenario(long scenario) {
        return Long.toString(scenario);
    }
}
