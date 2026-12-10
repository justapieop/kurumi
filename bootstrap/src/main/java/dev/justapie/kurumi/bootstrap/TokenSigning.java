package dev.justapie.kurumi.bootstrap;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import dev.justapie.kurumi.application.token.ports.in.TokenSigner;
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

    @Bean
    @Profile("(dev | test) & !prod")
    SigningKey localSigningKey() throws JOSEException {
        var key = new RSAKeyGenerator(2048).keyIDFromThumbprint(true).generate();
        return new SigningKey(key.getKeyID(), new RSASSASigner(key));
    }

    @Bean
    TokenSigner tokenSigner(SigningKey key, @Value("${kurumi.token.issuer:kurumi}") String issuer,
            @Value("${kurumi.token.ttl:5m}") Duration ttl) {
        if (issuer.isBlank() || ttl.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("Token signing requires an issuer and a TTL of at least one second");
        }
        var header = new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).keyID(key.id()).build();
        return data -> {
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
