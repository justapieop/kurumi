package dev.justapie.kurumi.infrastructure.common.config;

import java.net.URI;
import java.net.URISyntaxException;
import org.jspecify.annotations.Nullable;

public record RedisEndpoint(String host, int port, boolean tls, @Nullable Integer database) {
    public static RedisEndpoint parse(String url) {
        try {
            var uri = new URI(url);
            boolean tls = "rediss".equals(uri.getScheme());
            String path = uri.getRawPath();
            if ((!tls && !"redis".equals(uri.getScheme())) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")
                    || !path.matches("/?[0-9]*")) {
                throw invalid();
            }
            Integer database = path.length() > 1 ? Integer.valueOf(path.substring(1)) : null;
            return new RedisEndpoint(uri.getHost(), uri.getPort() == -1 ? 6379 : uri.getPort(), tls, database);
        } catch (URISyntaxException | NumberFormatException ex) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Expected credential-free REDIS_URL using redis:// or rediss://");
    }
}
