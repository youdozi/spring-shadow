package local.shadow.boot;

import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import local.shadow.RemoteTrace;
import local.shadow.ExternalReplay;
import local.shadow.Shadow;

public record RemoteTargetOperation<I, O>(RemoteContract contract, Function<Map<String, Long>, I> decode,
                                          Shadow.Operation<I, O, ? extends Exception> candidate) {
    public RemoteTargetOperation {
        Objects.requireNonNull(contract);
        Objects.requireNonNull(decode);
        Objects.requireNonNull(candidate);
    }

    RemoteTrace execute(Map<String, Long> fields, Shadow shadow, RemoteTrace.Definition definition,
                        ExternalReplay.Payload replay) throws Exception {
        return shadow.captureRemoteFrom(() -> decode.apply(fields), candidate, contract.projection(), definition, replay);
    }
}
