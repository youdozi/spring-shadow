package pilot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/** Damages every n-th original response on purpose, to prove that the test tool notices. Off unless requested. */
@Component
@RestController
@ConditionalOnProperty("pilot.fault")
class Faults extends OncePerRequestFilter {
    private final String fault;
    private final int every;
    private final AtomicLong requests = new AtomicLong();
    private final AtomicLong injected = new AtomicLong();
    private final List<Object> leaked = new ArrayList<>();

    Faults(@Value("${pilot.fault}") String fault, @Value("${pilot.fault-every:200}") int every) {
        this.fault = fault;
        this.every = every;
    }

    @GetMapping("/pilot/faults")
    Map<String, Long> injected() {
        return Map.of("injected", injected.get());
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/pilot") || path.startsWith("/actuator");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (requests.incrementAndGet() % every != 0) {
            chain.doFilter(request, response);
            return;
        }
        injected.incrementAndGet();
        switch (fault) {
            case "body" -> {
                var copy = new ContentCachingResponseWrapper(response);
                chain.doFilter(request, copy);
                // One changed digit keeps the length and the status.
                byte[] body = copy.getContentAsByteArray();
                for (int i = body.length - 1; i >= 0; i--) {
                    if (body[i] >= '0' && body[i] <= '9') {
                        body[i] = (byte) (body[i] == '9' ? '0' : body[i] + 1);
                        break;
                    }
                }
                response.setContentLength(body.length);
                response.getOutputStream().write(body);
            }
            case "status" -> {
                response.setStatus(500);
                response.getOutputStream().write("{}".getBytes(StandardCharsets.UTF_8));
            }
            case "header" -> {
                response.setHeader("X-Unexpected", "1");
                chain.doFilter(request, response);
            }
            case "drop" -> {
                // Promise more bytes than are sent, so the client sees a broken response.
                response.setContentLength(1000);
                response.getOutputStream().write('{');
                response.flushBuffer();
            }
            case "delay" -> {
                pause(20);
                chain.doFilter(request, response);
            }
            case "leak" -> {
                synchronized (leaked) {
                    leaked.add(new byte[100_000]);
                }
                var thread = new Thread(() -> pause(3_600_000), "leaked");
                thread.setDaemon(true);
                thread.start();
                chain.doFilter(request, response);
            }
            default -> throw new IllegalArgumentException(fault);
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
