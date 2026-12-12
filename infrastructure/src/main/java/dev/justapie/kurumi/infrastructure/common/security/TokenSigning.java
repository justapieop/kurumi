package dev.justapie.kurumi.infrastructure.common.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.function.Function;
import java.util.function.Supplier;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import dev.justapie.kurumi.application.token.ports.out.TokenSigner;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
public class TokenSigning {
    public record SigningKey(String id, JWSSigner signer) {}
    public record TokenKeys(Supplier<SigningKey> current, Function<String, PublicKey> verificationKey) {}

    @Bean
    @Profile("(dev | test) & !prod")
    public TokenKeys localSigningKey() throws GeneralSecurityException {
        var pair = KeyPairGenerator.getInstance(MlDsa.ALG.getName()).generateKeyPair();
        String kid = Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(pair.getPublic().getEncoded())).toString();
        var key = new SigningKey(kid, MlDsa.signer(pair.getPrivate()));
        return new TokenKeys(() -> key, id -> kid.equals(id) ? pair.getPublic() : null);
    }

    @Bean
    public org.springframework.security.oauth2.jwt.JwtDecoder jwtDecoder(TokenKeys key,
            @Value("${kurumi.token.issuer:kurumi}") String issuer) {
        return MlDsa.decoder(key.verificationKey(), issuer);
    }

    @Bean
    public TokenSigner tokenSigner(TokenKeys keys, @Value("${kurumi.token.issuer:kurumi}") String issuer,
            @Value("${kurumi.token.ttl:5m}") Duration ttl) {
        if (issuer.isBlank() || ttl.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("Token signing requires an issuer and a TTL of at least one second");
        }
        return data -> {
            var key = keys.current().get();
            var header = new JWSHeader.Builder(MlDsa.ALG).type(JOSEObjectType.JWT).keyID(key.id()).build();
            Instant now = Instant.now();
            var claims = new JWTClaimsSet.Builder().issuer(issuer).issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plus(ttl))).claim("data", Objects.requireNonNull(data)).build();
            var jwt = new SignedJWT(header, claims);
            try {
                jwt.sign(key.signer());
                return jwt.serialize();
            } catch (JOSEException e) {
                throw new IllegalStateException("Token signing failed", e);
            }
        };
    }
}
