package local.shadow.boot;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;

import org.springframework.beans.propertyeditors.URIEditor;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("shadow")
record RemoteProperties(@DefaultValue("LOCAL") ExecutionMode mode, Role role, Target target, String contractLocation,
                        @DefaultValue("65536") int maxPayloadBytes,
                        @DefaultValue("false") boolean remoteHeadOptimization,
                        @DefaultValue("false") boolean remoteAsyncHttp,
                        @DefaultValue("false") boolean remoteConnectionPreparation,
                        @DefaultValue("1") int remotePreparationConnections, Duration remotePreparationTimeout) {
    enum ExecutionMode { LOCAL, REMOTE }

    enum Role { SOURCE, TARGET }

    record Target(URI url, int port, String token, int replayCapacity, String apiKey, String bindAddress, boolean tls) {
        // Bind the URL as text so a malformed value never appears in a conversion error.
        @ConstructorBinding
        Target(String url, String token, @DefaultValue("0") int port,
               @DefaultValue("32768") int replayCapacity, String apiKey,
               @DefaultValue("127.0.0.1") String bindAddress, @DefaultValue("false") boolean tls) {
            this(parseUrl(url), port, token, replayCapacity, apiKey, bindAddress, tls);
        }

        Target {
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("Invalid shadow.target.port=" + port + " (expected 0..65535)");
            }
            if (replayCapacity < 1 || replayCapacity > 262_144) {
                throw new IllegalArgumentException("Invalid shadow.target.replay-capacity=" + replayCapacity
                        + " (expected 1..262144)");
            }
        }

        private static URI parseUrl(String value) {
            var editor = new URIEditor();
            try {
                editor.setAsText(value);
                return (URI) editor.getValue();
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid shadow.target.url");
            }
        }

        RemoteCredential credential() {
            if ((token == null) == (apiKey == null)) {
                throw new IllegalArgumentException(
                        "Configure exactly one dedicated shadow.target.token or shadow.target.api-key");
            }
            String secret = token == null ? apiKey : token;
            if (!secret.matches("[A-Za-z0-9_-]{32,128}")) {
                throw new IllegalArgumentException(
                        "shadow.target.token or shadow.target.api-key must be 32..128 ASCII letters, digits, underscores or hyphens");
            }
            return token == null ? new RemoteCredential(RemoteCredential.API_KEY, secret)
                    : new RemoteCredential("Authorization", "Bearer " + secret);
        }

        InetSocketAddress listener() {
            if (!tls && !"127.0.0.1".equals(bindAddress)) {
                throw new IllegalArgumentException("A non-default shadow.target.bind-address requires shadow.target.tls=true");
            }
            var listener = new InetSocketAddress(bindAddress, port);
            if (listener.isUnresolved()) {
                throw new IllegalArgumentException("Invalid shadow.target.bind-address");
            }
            return listener;
        }

        URI sourceUrl() {
            if (url == null) {
                if (port == 0) {
                    throw new IllegalArgumentException("REMOTE SOURCE requires shadow.target.port or shadow.target.url");
                }
                return URI.create("http://127.0.0.1:" + port + RemoteWire.PATH);
            }
            boolean localHttp = "http".equals(url.getScheme()) && "127.0.0.1".equals(url.getHost()) && url.getPort() > 0;
            boolean https = "https".equals(url.getScheme()) && url.getPort() != 0;
            if ((!localHttp && !https) || url.getHost() == null
                    || url.getPort() > 65535 || url.getRawUserInfo() != null
                    || !RemoteWire.PATH.equals(url.getRawPath()) || url.getRawQuery() != null
                    || url.getRawFragment() != null) {
                throw new IllegalArgumentException("Configure shadow.target.url as loopback HTTP or HTTPS with path " + RemoteWire.PATH);
            }
            return url;
        }

        @Override
        public String toString() {
            return "Target[port=" + port + "]";
        }
    }

    RemoteProperties {
        if (remotePreparationConnections < 1 || remotePreparationConnections > HttpConnectionPreparation.MAX_CONNECTIONS) {
            throw new IllegalArgumentException("Invalid shadow.remote-preparation-connections=" + remotePreparationConnections
                    + " (expected 1.." + HttpConnectionPreparation.MAX_CONNECTIONS + ")");
        }
        if (maxPayloadBytes < 256 || maxPayloadBytes > 1_048_576) {
            throw new IllegalArgumentException("Invalid shadow.max-payload-bytes=" + maxPayloadBytes + " (expected 256..1048576)");
        }
        if (remotePreparationTimeout != null && (remotePreparationTimeout.compareTo(Duration.ofMillis(100)) < 0
                || remotePreparationTimeout.compareTo(Duration.ofSeconds(10)) > 0)) {
            throw new IllegalArgumentException("Invalid shadow.remote-preparation-timeout=" + remotePreparationTimeout
                    + " (expected 100ms..10s)");
        }
    }

    Target requiredTarget() {
        if (target == null) {
            throw new IllegalArgumentException(role == Role.SOURCE
                    ? "REMOTE SOURCE requires a dedicated credential and shadow.target.port or shadow.target.url"
                    : "REMOTE TARGET requires a dedicated credential");
        }
        return target;
    }
}
