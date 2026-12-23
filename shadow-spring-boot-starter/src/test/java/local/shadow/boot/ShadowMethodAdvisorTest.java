package local.shadow.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import local.shadow.Report;
import local.shadow.ReportCollector;
import local.shadow.ShadowSettings;
import local.shadow.ValueComparator;
import local.shadow.boot.annotation.Shadow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ShadowMethodAdvisorTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ShadowAutoConfiguration.class));

    @Test
    void comparesWithoutConfigurationAndLogsOnlyFieldPaths(CapturedOutput output) {
        runner.withBean(Pricing.class).run(context -> {
            assertThat(context.getBean(Pricing.class).calculate(450)).isEqualTo(new Quote(450, "original-private"));
            await().untilAsserted(() -> assertThat(output.getOut()).contains("status=COMPARED", "mismatches=1",
                    "FieldChange[path=total, before=<withheld>, after=<withheld>]", "FieldChange[path=account, before=<withheld>, after=<withheld>]")
                    .doesNotContain("original-private", "candidate-private"));
        });
    }

    @Test
    void honorsCustomCollectorAndSafeValuePaths() {
        var differences = new LinkedBlockingQueue<List<Report.FieldChange>>();
        runner.withBean(Pricing.class).withBean(ReportCollector.Detailed.class, () -> (report, fields) -> differences.add(fields))
                .withPropertyValues("shadow.differences.value-paths[0]=total")
                .run(context -> {
                    assertThat(context.getBean(Pricing.class).calculate(450).total()).isEqualTo(450);
                    assertThat(differences.poll(5, TimeUnit.SECONDS)).containsExactly(
                            new Report.FieldChange("total", "450", "480"),
                            new Report.FieldChange("account", null, null));
                });
    }

    @Test
    void honorsDisabledSamplingAndCustomBeans() {
        var annotated = runner.withBean(Pricing.class);
        for (String setting : new String[] {"shadow.enabled=false", "shadow.sample-rate=0"}) {
            annotated.withPropertyValues(setting).run(context -> {
                assertThat(context.getBean(Pricing.class).calculate(450).total()).isEqualTo(450);
                assertThat(context.getBean(local.shadow.Shadow.class).candidateSubmissionCount()).isZero();
            });
        }
        var reports = new LinkedBlockingQueue<Report>();
        annotated.withBean(ValueComparator.class, () -> (operation, key, before, after) -> true)
                .withBean(ReportCollector.class, () -> reports::add).run(context -> {
                    context.getBean(Pricing.class).calculate(450);
                    var report = reports.poll(5, TimeUnit.SECONDS);
                    assertThat(report).isNotNull();
                    assertThat(report.finalCheck().value()).isEqualTo(Report.Verdict.MATCH);
                });
        annotated.withBean(local.shadow.Shadow.class, () -> new local.shadow.Shadow(
                new ShadowSettings(false, 1, Duration.ofMillis(250), 1, 4, 4, local.shadow.Policy.OFF, Map.of()),
                ValueComparator.DEEP_EQUALS, reports::add)).run(context -> {
                    assertThat(context.getBean(Pricing.class).calculate(450).total()).isEqualTo(450);
                    assertThat(context.getBean(local.shadow.Shadow.class).candidateSubmissionCount()).isZero();
                });
    }

    @Test
    void canActivateAStartupDisabledAnnotationAndChangeItsRate() {
        var reports = new LinkedBlockingQueue<Report>();
        runner.withBean(Pricing.class).withBean(ReportCollector.class, () -> reports::add)
                .withPropertyValues("shadow.enabled=false", "shadow.runtime-control.enabled=true")
                .run(context -> {
                    var engine = context.getBean(local.shadow.Shadow.class);
                    var pricing = context.getBean(Pricing.class);
                    assertThat(pricing.calculate(450).total()).isEqualTo(450);
                    assertThat(engine.candidateSubmissionCount()).isZero();
                    engine.configureRuntime(new local.shadow.Shadow.RuntimeConfiguration(true, 1));
                    assertThat(pricing.calculate(450).total()).isEqualTo(450);
                    assertThat(reports.poll(5, TimeUnit.SECONDS).status()).isEqualTo(Report.Status.COMPARED);
                    engine.configureRuntime(new local.shadow.Shadow.RuntimeConfiguration(true, 0));
                    assertThat(pricing.calculate(450).total()).isEqualTo(450);
                    engine.configureRuntime(new local.shadow.Shadow.RuntimeConfiguration(false, 1));
                    assertThat(pricing.calculate(450).total()).isEqualTo(450);
                    assertThat(engine.candidateSubmissionCount()).isOne();
                    assertThat(engine.currentSampleRate()).isZero();
                });
    }

    /** 0.10.0 skipped the second candidate, because 1.8 s plus an eighth is longer than the whole timeout. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCandidateThatTakesMostOfTheTimeoutRunsOnAFreeWorker(boolean adaptive) {
        var reports = new LinkedBlockingQueue<Report>();
        runner.withBean(Slow.class).withBean(ReportCollector.class, () -> reports::add)
                .withPropertyValues("shadow.timeout=2s", "shadow.adaptive-sampling.enabled=" + adaptive).run(context -> {
                    for (int call = 0; call < 2; call++) {
                        assertThat(context.getBean(Slow.class).calculate(call)).isEqualTo(call);
                        var report = reports.poll(5, TimeUnit.SECONDS);
                        assertThat(report).isNotNull();
                        assertThat(report.status()).isEqualTo(Report.Status.COMPARED);
                    }
                });
    }

    @Test
    void preservesTheOriginalResultAndExceptionWhenEitherMethodFails() {
        var reports = new LinkedBlockingQueue<Report>();
        runner.withBean(Failing.class).withBean(ReportCollector.class, () -> reports::add).run(context -> {
            Failing bean = context.getBean(Failing.class);
            assertThatThrownBy(() -> bean.calculate(false)).isSameAs(Failing.ORIGINAL);
            assertThat(bean.calculate(true)).isPositive();
            var report = reports.poll(5, TimeUnit.SECONDS);
            assertThat(report).isNotNull();
            assertThat(report.status()).isEqualTo(Report.Status.CANDIDATE_FAILED);
            assertThat(context.getBean(local.shadow.Shadow.class).candidateSubmissionCount()).isOne();
        });
    }

    @Test
    void supportsAnInterfaceProxyAndAvoidsNestedProgrammaticComparisons() {
        var reports = new LinkedBlockingQueue<Report>();
        runner.withBean(InterfacePricing.class).withBean(ReportCollector.class, () -> reports::add)
                .withPropertyValues("shadow.enabled=true")
                .run(context -> {
                    var bean = context.getBean(PricingOperations.class);
                    var engine = context.getBean(local.shadow.Shadow.class);
                    assertThat(bean.calculate(450)).isEqualTo(450);
                    var annotated = reports.poll(5, TimeUnit.SECONDS);
                    assertThat(annotated).isNotNull();
                    assertThat(annotated.finalCheck().value()).isEqualTo(Report.Verdict.MISMATCH);

                    assertThat(engine.compare("outer", () -> bean.calculate(450), () -> 480)).isEqualTo(450);
                    var outer = reports.poll(5, TimeUnit.SECONDS);
                    assertThat(outer).isNotNull();
                    assertThat(outer.operation()).isEqualTo("outer");
                    assertThat(engine.candidateSubmissionCount()).isEqualTo(2);
                });
    }

    @Test
    void explainsTheInvalidAnnotationAndSettings() {
        runner.withBean(Invalid.class).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("Invalid @Shadow configuration for public int " + Invalid.class.getName()
                        + ".calculate(int): declare a distinct public target 'missing' on the same Bean with identical parameter types"));
        runner.withPropertyValues("shadow.sample-rate=2").run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("Set shadow.sample-rate between 0 and 1, not 2.0"));
        runner.withPropertyValues("shadow.differences.value-paths[0]=*").run(context ->
                assertThat(context.getStartupFailure()).hasStackTraceContaining("Configure shadow.differences.value-paths"));
        runner.withPropertyValues("shadow.comparison.rules[0].path=nested.text",
                "shadow.comparison.rules[0].kind=NUMERIC_TOLERANCE",
                "shadow.comparison.rules[0].numeric-tolerance=-1").run(context ->
                        assertThat(context.getStartupFailure()).hasStackTraceContaining("Invalid comparison rule"));
    }

    @Test
    void bindsRulesAndWithholdsIgnoredValuesEvenWhenPreviewWasConfigured() {
        runner.withPropertyValues("shadow.comparison.rules[0].path=nested.text",
                "shadow.comparison.rules[0].kind=IGNORE", "shadow.differences.value-paths[0]=nested.text")
                .run(context -> {
                    var comparator = context.getBean(local.shadow.ValueComparator.class);
                    var before = new Envelope(new Text("private-before"));
                    var after = new Envelope(new Text("private-after"));
                    var applied = new java.util.ArrayList<local.shadow.ComparisonRules.Applied>();
                    assertThat(comparator.matches("test", null, before, after, applied::add)).isTrue();
                    assertThat(comparator.differences("test", before, after)).isEmpty();
                    assertThat(applied).containsExactly(new local.shadow.ComparisonRules.Applied(
                            "nested.text", local.shadow.ComparisonRules.Kind.IGNORE));
                });
    }

    @Test
    void boundsNestedFieldPreviewsAndKeepsLogsSingleLine() {
        var comparator = new RecordValueComparator(new DifferenceProperties(List.of("nested.text"), List.of()));
        var changes = comparator.differences("test", new Envelope(new Text("\n" + "x".repeat(200))),
                new Envelope(new Text(null)));
        assertThat(changes).hasSize(1);
        var change = changes.get(0);
        assertThat(change.path()).isEqualTo("nested.text");
        assertThat(change.before()).hasSize(80).doesNotContain("\n").endsWith("…\"");
        assertThat(change.after()).isEqualTo("null");
    }

    @Test
    void masksSensitiveNamesAndConfiguredSubtreesEvenWhenAllowlisted() {
        var before = new SecretEnvelope("old-token", new Text("old-value"));
        var after = new SecretEnvelope("new-token", new Text("new-value"));
        var comparator = new RecordValueComparator(new DifferenceProperties(
                List.of("accessToken", "privateDetails.text"), List.of("privateDetails")));
        assertThat(comparator.differences("test", before, after)).containsExactly(
                new Report.FieldChange("accessToken", null, null),
                new Report.FieldChange("privateDetails.text", null, null));
    }

    record SecretEnvelope(String accessToken, Text privateDetails) {
    }

    @Test
    void capsReportedFields() {
        var comparator = new RecordValueComparator(new DifferenceProperties(List.of(), List.of()));
        var before = new Many(1, 1, 1, 1, 1, 1, 1, 1, 1);
        var after = new Many(2, 2, 2, 2, 2, 2, 2, 2, 2);
        assertThat(comparator.differences("test", before, after)).hasSize(8);
    }

    record Many(int a, int b, int c, int d, int e, int f, int g, int h, int i) {
    }

    record Quote(int total, String account) {
    }

    record Envelope(Text nested) {
    }

    record Text(String text) {
    }

    static class Pricing {
        @Shadow(target = "newCalculate")
        public Quote calculate(int total) {
            return new Quote(total, "original-private");
        }

        public Quote newCalculate(int total) {
            return new Quote(total + 30, "candidate-private");
        }
    }

    interface PricingOperations {
        int calculate(int amount);
        int newCalculate(int amount);
    }

    static class InterfacePricing implements PricingOperations {
        @Override
        @Shadow(target = "newCalculate")
        public int calculate(int amount) {
            return amount;
        }

        @Override
        public int newCalculate(int amount) {
            return amount + 30;
        }
    }

    static class Slow {
        @Shadow(target = "newCalculate")
        public int calculate(int amount) {
            return amount;
        }

        public int newCalculate(int amount) throws InterruptedException {
            Thread.sleep(1_800);
            return amount;
        }
    }

    static class Failing {
        static final IOException ORIGINAL = new IOException("original");

        @Shadow(target = "newCalculate")
        public int calculate(boolean succeeds) throws IOException {
            if (!succeeds) {
                throw ORIGINAL;
            }
            return 2;
        }

        public int newCalculate(boolean succeeds) {
            throw new IllegalStateException("candidate");
        }
    }

    static class Invalid {
        @Shadow(target = "missing")
        public int calculate(int amount) {
            return amount;
        }
    }
}
