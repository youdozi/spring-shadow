package local.shadow;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;

@Internal
public final class ShadowTelemetry {
    static final ShadowTelemetry DISABLED = new ShadowTelemetry();
    private static final String TRACEPARENT = "traceparent";
    private static final W3CTraceContextPropagator W3C = W3CTraceContextPropagator.getInstance();
    private static final TextMapGetter<String> TRACEPARENT_GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String value) {
            return List.of(TRACEPARENT);
        }

        @Override
        public String get(String value, String key) {
            return TRACEPARENT.equals(key) ? value : null;
        }
    };
    private final OpenTelemetry telemetry;

    private ShadowTelemetry() {
        telemetry = null;
    }

    public ShadowTelemetry(OpenTelemetry telemetry) {
        this.telemetry = Objects.requireNonNull(telemetry);
    }

    public boolean enabled() {
        return telemetry != null;
    }

    Context current() {
        if (telemetry != null) {
            try {
                return Context.current();
            } catch (RuntimeException | LinkageError | AssertionError ignored) {
                // Context storage is supplied by the application.
            }
        }
        return null;
    }

    private static Scope activate(Context context) {
        try {
            return context == null ? Scope.noop() : context.makeCurrent();
        } catch (RuntimeException | LinkageError | AssertionError ignored) {
            return Scope.noop();
        }
    }

    static Scope restore(Context context) {
        if (context == null) {
            return Scope.noop();
        }
        Scope scope = activate(context);
        return () -> closeSafely(scope);
    }

    private static void closeSafely(Scope scope) {
        try {
            scope.close();
        } catch (RuntimeException | LinkageError | AssertionError ignored) {
            // Instrumentation must not override the calculation outcome.
        }
    }

    <T, E extends Throwable> T run(String name, Shadow.StepInvocation<T, E> invocation) throws E {
        if (telemetry == null) {
            return invocation.proceed();
        }
        try (Stage stage = start(name, SpanKind.INTERNAL, current())) {
            try {
                return invocation.proceed();
            } catch (Throwable failure) {
                stage.error();
                throw failure;
            }
        }
    }

    public Stage client() {
        return start("shadow.http.client", SpanKind.CLIENT, current());
    }

    public Stage asyncClient() {
        return start("shadow.http.client", SpanKind.CLIENT, current(), false);
    }

    void markExternalReplay() {
        try {
            Span.current().setAttribute("shadow.external.replay.comparison", true);
        } catch (RuntimeException | LinkageError | AssertionError ignored) {
            // Instrumentation must not override the calculation outcome.
        }
    }

    public Stage server(List<String> traceparents) {
        if (telemetry == null) {
            return Stage.NONE;
        }
        Context parent = Context.root();
        if (traceparents != null && traceparents.size() == 1) {
            try {
                parent = W3C.extract(parent, traceparents.get(0), TRACEPARENT_GETTER);
            } catch (RuntimeException | LinkageError | AssertionError ignored) {
                // A malformed or unusable upstream context starts a new trace.
            }
        }
        return start("shadow.http.server", SpanKind.SERVER, parent);
    }

    private Stage start(String name, SpanKind kind, Context parent) {
        return start(name, kind, parent, true);
    }

    private Stage start(String name, SpanKind kind, Context parent, boolean scoped) {
        if (telemetry == null) {
            return Stage.NONE;
        }
        try {
            Tracer tracer = telemetry.getTracer("local.shadow");
            var builder = tracer.spanBuilder(name).setSpanKind(kind);
            Span span = (parent == null ? builder.setNoParent() : builder.setParent(parent)).startSpan();
            if (!scoped) {
                return new Stage(span, Scope.noop());
            }
            try {
                return new Stage(span, activate(span.storeInContext(parent == null ? Context.root() : parent)));
            } catch (RuntimeException | LinkageError | AssertionError ignored) {
                return new Stage(span, Scope.noop());
            }
        } catch (RuntimeException | LinkageError | AssertionError ignored) {
            return Stage.NONE;
        }
    }

    @Internal
    public static final class Stage implements AutoCloseable {
        private static final Stage NONE = new Stage(null, Scope.noop());
        private final Span span;
        private final Scope scope;

        private Stage(Span span, Scope scope) {
            this.span = span;
            this.scope = scope;
        }

        public void injectTraceparent(Consumer<String> header) {
            if (span != null) {
                try {
                    W3C.inject(Context.root().with(span), header, (setter, key, value) -> {
                        if (TRACEPARENT.equals(key)) {
                            setter.accept(value);
                        }
                    });
                } catch (RuntimeException | LinkageError | AssertionError ignored) {
                    // The original HTTP request can proceed without a trace header.
                }
            }
        }

        public void error() {
            if (span != null) {
                try {
                    span.setStatus(StatusCode.ERROR);
                } catch (RuntimeException | LinkageError | AssertionError ignored) {
                    // Avoid exporting exception content or changing the original exception.
                }
            }
        }

        @Override
        public void close() {
            if (span != null) {
                closeSafely(scope);
                try {
                    span.end();
                } catch (RuntimeException | LinkageError | AssertionError ignored) {
                    // Exporters may run synchronously on the calling thread.
                }
            }
        }
    }
}
