package local.shadow.boot;

import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import com.sun.net.httpserver.Headers;

final class RemoteCredential {
    static final String API_KEY = "X-Shadow-Api-Key";

    private final String name;
    private final String value;
    private final byte[] expected;

    RemoteCredential(String name, String value) {
        this.name = name;
        this.value = value;
        expected = value.getBytes(StandardCharsets.US_ASCII);
    }

    void apply(HttpRequest.Builder request) {
        request.header(name, value);
    }

    boolean matches(Headers headers) {
        String other = API_KEY.equals(name) ? "Authorization" : API_KEY;
        var credentials = headers.get(name);
        return !headers.containsKey(other) && credentials != null && credentials.size() == 1
                && MessageDigest.isEqual(expected, credentials.get(0).getBytes(StandardCharsets.UTF_8));
    }
}
