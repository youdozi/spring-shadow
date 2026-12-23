package local.shadow.boot;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import local.shadow.Internal;

@Internal
public final class HttpConnectionPreparation implements AutoCloseable {
    public static final String PATH = "/_shadow/v1/connection-ready";
    public static final String HEADER = "Shadow-Connection-Ready";
    static final int MAX_CONNECTIONS = 16;
    private static final Duration DEFAULT_MAX_TIMEOUT = Duration.ofSeconds(1);

    public enum Status { NOT_REQUESTED, RUNNING, SUCCEEDED, INCOMPATIBLE, TIMED_OUT, FAILED, CLOSED, AUTHENTICATION_FAILED }

    public record Result(Status status, int attempts, long elapsedNanos) {}

    private Result result = new Result(Status.NOT_REQUESTED, 0, 0);
    private Thread worker;

    HttpConnectionPreparation() {}

    static Duration defaultBudget(Duration timeout) {
        return timeout.compareTo(DEFAULT_MAX_TIMEOUT) < 0 ? timeout : DEFAULT_MAX_TIMEOUT;
    }

    synchronized boolean start(ManagedHttpClient client, URI origin, Duration timeout, int connections, RemoteCredential credential) {
        if (connections < 1 || connections > MAX_CONNECTIONS) {
            throw new IllegalArgumentException("Invalid connection preparation count");
        }
        if (result.status() != Status.NOT_REQUESTED) {
            return false;
        }
        long start = System.nanoTime();
        result = new Result(Status.RUNNING, 0, 0);
        worker = RemoteThreads.daemon("shadow-http-prepare", () -> prepare(client, origin.resolve(PATH),
                        timeout, start, connections, credential));
        worker.start();
        return true;
    }

    public synchronized Result result() {
        return result;
    }

    private void prepare(ManagedHttpClient client, URI endpoint, Duration budget, long start,
                         int connections, RemoteCredential credential) {
        Status status = Status.FAILED;
        int attempts = 0;
        var batch = new ArrayList<CompletableFuture<HttpResponse<Void>>>(connections);
        try {
            long remaining = budget.toNanos() - (System.nanoTime() - start);
            if (remaining <= 0) {
                status = Status.TIMED_OUT;
                return;
            }
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofNanos(remaining))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody());
            if (credential != null) {
                credential.apply(request);
            }
            HttpRequest head = request.build();
            if (connections == 1) {
                attempts++;
                status = compatible(client.send(head, HttpResponse.BodyHandlers.discarding()), credential != null);
            } else {
                for (int i = 0; i < connections; i++) {
                    if (Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    if (budget.toNanos() <= System.nanoTime() - start) {
                        status = Status.TIMED_OUT;
                        return;
                    }
                    batch.add(client.sendAsync(head, HttpResponse.BodyHandlers.discarding()));
                    attempts++;
                }
                status = Status.SUCCEEDED;
                for (var response : batch) {
                    Status outcome = compatible(response.get(Math.max(0, budget.toNanos() - (System.nanoTime() - start)),
                            TimeUnit.NANOSECONDS), credential != null);
                    if (outcome != Status.SUCCEEDED) {
                        status = outcome;
                        break;
                    }
                }
            }
            if (System.nanoTime() - start >= budget.toNanos()) {
                status = Status.TIMED_OUT;
            }
        } catch (HttpTimeoutException | TimeoutException timeout) {
            status = Status.TIMED_OUT;
        } catch (ExecutionException failure) {
            status = failure.getCause() instanceof HttpTimeoutException ? Status.TIMED_OUT : Status.FAILED;
        } catch (InterruptedException interrupted) {
            status = Status.FAILED;
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | LinkageError failure) {
            status = Status.FAILED;
        } finally {
            batch.forEach(response -> response.cancel(true));
            synchronized (this) {
                result = new Result(result.status() == Status.CLOSED ? Status.CLOSED : status,
                        attempts, System.nanoTime() - start);
                worker = null;
            }
        }
    }

    private static Status compatible(HttpResponse<?> response, boolean authenticated) {
        if (authenticated && (response.statusCode() == 401 || response.statusCode() == 403)) {
            return Status.AUTHENTICATION_FAILED;
        }
        return response.statusCode() == 204 && response.headers().allValues(HEADER).equals(List.of("1"))
                ? Status.SUCCEEDED : Status.INCOMPATIBLE;
    }

    @Override
    public synchronized void close() {
        if (worker != null) {
            worker.interrupt();
        }
        result = new Result(Status.CLOSED, result.attempts(), result.elapsedNanos());
    }
}
