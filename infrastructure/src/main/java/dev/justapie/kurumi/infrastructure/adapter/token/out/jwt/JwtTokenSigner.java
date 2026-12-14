package dev.justapie.kurumi.infrastructure.adapter.token.out.jwt;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import dev.justapie.kurumi.application.token.ports.out.TokenSigner;
import dev.justapie.kurumi.infrastructure.common.security.MlDsa;
import dev.justapie.kurumi.infrastructure.common.security.SigningKey;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.function.Supplier;

public final class JwtTokenSigner implements TokenSigner {
    private final Supplier<SigningKey> currentKey;
    private final String issuer;
    private final Duration ttl;

    public JwtTokenSigner(Supplier<SigningKey> currentKey, String issuer, Duration ttl) {
        if (issuer.isBlank() || ttl.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("Token signing requires an issuer and a TTL of at least one second");
        }
        this.currentKey = Objects.requireNonNull(currentKey);
        this.issuer = issuer;
        this.ttl = ttl;
    }

    @Override
    public String sign(String data) {
        // Resolve once so the header and signature use the same key across rotations.
        var key = this.currentKey.get();
        var header = new JWSHeader.Builder(MlDsa.ALG).type(JOSEObjectType.JWT).keyID(key.id()).build();
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder()
                .issuer(this.issuer)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(this.ttl)))
                .claim("data", Objects.requireNonNull(data))
                .build();
        var jwt = new SignedJWT(header, claims);
        try {
            jwt.sign(key.signer());
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("Token signing failed", e);
        }
    }
}
