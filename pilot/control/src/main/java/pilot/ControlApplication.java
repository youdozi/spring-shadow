package pilot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import pilot.Model.Quote;
import pilot.Model.Summary;

@SpringBootApplication
public class ControlApplication {
    public static void main(String[] args) {
        SpringApplication.run(ControlApplication.class, args);
    }

    @Bean
    Operations operations(Originals originals) {
        return new Operations() {
            @Override
            public Summary summary(int customer) {
                return originals.summary(customer);
            }

            @Override
            public long total(int customer) {
                return originals.total(customer);
            }

            @Override
            public long quote(Quote quote) {
                return originals.quote(quote);
            }
        };
    }
}
