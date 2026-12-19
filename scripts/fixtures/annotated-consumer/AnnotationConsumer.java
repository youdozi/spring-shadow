package example;

import local.shadow.boot.annotation.Shadow;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.stereotype.Service;

@SpringBootApplication
public class AnnotationConsumer {
    public static void main(String[] args) throws InterruptedException {
        try (var context = SpringApplication.run(AnnotationConsumer.class, args)) {
            Quote quote = context.getBean(Pricing.class).calculate(450);
            System.out.println("quote=" + quote.totalCents());

            var engine = context.getBean(local.shadow.Shadow.class);
            long deadline = System.nanoTime() + 3_000_000_000L;
            while (engine.candidateSubmissionCount() > 0 && engine.reportDeliveryCount() == 0
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
        }
    }
}

@Service
class Pricing {
    @Shadow(target = "newCalculate")
    public Quote calculate(int cents) {
        return new Quote(cents, "fixture-original-private");
    }

    public Quote newCalculate(int cents) {
        return new Quote(cents + 30, "fixture-candidate-private");
    }
}

record Quote(int totalCents, String account) {
}
