package dev.justapie.kurumi.infrastructure.auth.providers;

import dev.justapie.kurumi.infrastructure.auth.LoginMethodProvider;
import dev.justapie.kurumi.infrastructure.auth.LoginMethodRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;
import java.util.Set;

@Component
public class OAuth2Provider implements LoginMethodProvider {
    public static final String CALLBACK_PATH = "/auth/oauth2/callback/{provider}";
    private final URI origin;

    public OAuth2Provider(@Value("${PUBLIC_BASE_URL:}") String publicBaseUrl) {
        if (!publicBaseUrl.isEmpty() && !isValidOrigin(publicBaseUrl)) {
            throw new IllegalArgumentException("PUBLIC_BASE_URL must be an HTTPS origin or HTTP loopback origin");
        }
        this.origin = URI.create(publicBaseUrl);
    }

    public static boolean isValidOrigin(String value) {
        try {
            var uri = new URI(value);
            return uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getPort() != 0 && uri.getPort() <= 65535
                    && (uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))
                    && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && ("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme())
                        && Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost())));
        } catch (URISyntaxException invalid) {
            return false;
        }
    }

    // Browser origins omit default ports and never include a trailing slash.
    public boolean matchesOrigin(String value) {
        if (!this.origin.isAbsolute()) return false;
        int port = this.origin.getPort();
        int defaultPort = "https".equals(this.origin.getScheme()) ? 443 : 80;
        String expected = this.origin.getScheme() + "://" + this.origin.getHost()
                + (port == -1 || port == defaultPort ? "" : ":" + port);
        return expected.equalsIgnoreCase(value);
    }

    @Override
    public Optional<URI> callbackUrl(String id) {
        if (!LoginMethodRegistry.isValid(id)) {
            return Optional.empty();
        }
        return Optional.of(this.origin.resolve(CALLBACK_PATH.replace("{provider}", id)));
    }

    @Override
    public String type() {
        return "OAUTH2";
    }

    @Override
    public Optional<String> fixedId() {
        return Optional.empty();
    }
}
