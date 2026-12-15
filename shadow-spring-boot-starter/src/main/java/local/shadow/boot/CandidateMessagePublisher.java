package local.shadow.boot;

import java.util.Objects;
import java.util.function.Consumer;

import local.shadow.CandidateExecution;
import local.shadow.CandidateExecution.Boundary;

public final class CandidateMessagePublisher<T> implements Consumer<T> {
    private final Consumer<T> delegate;

    public CandidateMessagePublisher(Consumer<T> delegate) {
        this.delegate = Objects.requireNonNull(delegate);
    }

    @Override
    public void accept(T message) {
        CandidateExecution.check(Boundary.MESSAGE);
        delegate.accept(message);
    }
}
