package local.shadow.boot;

import java.net.URI;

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
                        @DefaultValue("1") int remotePreparationConnections) {
    enum ExecutionMode { LOCAL, REMOTE }

    enum Role { SOURCE, TARGET }

    record Target(URI url, int port, String token, int replayCapacity) {
        // Bind the URL as text so a malformed value never appears in a conversion error.
        @ConstructorBinding
        Target(String url, String token, @DefaultValue("0") int port,
               @DefaultValue("32768") int replayCapacity) {
            this(parseUrl(url), port, token, replayCapacity);
        }

        Target {
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("Invalid shadow.target.port");
            }
            if (replayCapacity < 1 || replayCapacity > 262_144) {
                throw new IllegalArgumentException("Invalid shadow.target.replay-capacity (expected 1..262144)");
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

        String authorization() {
            if (token == null || !token.matches("[A-Za-z0-9_-]{32,128}")) {
                throw new IllegalArgumentException(
                        "Configure a dedicated shadow.target.token (32..128 ASCII letters, digits, underscores or hyphens)");
            }
            return "Bearer " + token;
        }

        URI sourceUrl() {
            if (url == null) {
                if (port == 0) {
                    throw new IllegalArgumentException("REMOTE SOURCE requires shadow.target.port or shadow.target.url");
                }
                return URI.create("http://127.0.0.1:" + port + RemoteWire.PATH);
            }
            if (!"http".equals(url.getScheme()) || !"127.0.0.1".equals(url.getHost())
                    || url.getPort() < 1 || url.getPort() > 65535 || url.getRawUserInfo() != null
                    || !RemoteWire.PATH.equals(url.getRawPath()) || url.getRawQuery() != null
                    || url.getRawFragment() != null) {
                throw new IllegalArgumentException("Configure shadow.target.url as http://127.0.0.1:<port>" + RemoteWire.PATH);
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
            throw new IllegalArgumentException("Invalid shadow.remote-preparation-connections");
        }
        if (maxPayloadBytes < 256 || maxPayloadBytes > 1_048_576) {
            throw new IllegalArgumentException("Invalid shadow.max-payload-bytes");
        }
    }

    Target requiredTarget() {
        if (target == null) {
            throw new IllegalArgumentException(role == Role.SOURCE
                    ? "REMOTE SOURCE requires shadow.target.token and shadow.target.port or shadow.target.url"
                    : "REMOTE TARGET requires shadow.target.token");
        }
        return target;
    }
}
