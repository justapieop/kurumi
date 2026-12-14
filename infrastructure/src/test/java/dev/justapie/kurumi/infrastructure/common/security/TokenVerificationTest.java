package dev.justapie.kurumi.infrastructure.common.security;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.Date;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtException;
import static org.junit.jupiter.api.Assertions.*;

public class TokenVerificationTest {
    @Test
    public void requiresTrustedKidIssuerAndValidTimestamps() throws Exception {
        var config = new TokenSigning();
        var keys = config.localSigningKey();
        var key = keys.current().get();
        var decoder = config.jwtDecoder(keys, "kurumi");
        Instant now = Instant.now();
        var valid = new JWTClaimsSet.Builder().issuer("kurumi").expirationTime(Date.from(now.plusSeconds(300))).build();
        assertEquals("kurumi", decoder.decode(this.sign(key, key.id(), valid)).getClaimAsString("iss"));
        assertThrows(JwtException.class, () -> decoder.decode(this.sign(key, null, valid)));
        assertThrows(JwtException.class, () -> decoder.decode(this.sign(key, "other:v1", valid)));
        for (var invalid : new JWTClaimsSet[] {
                new JWTClaimsSet.Builder(valid).issuer("different").build(),
                new JWTClaimsSet.Builder().issuer("kurumi").build(),
                new JWTClaimsSet.Builder(valid).expirationTime(Date.from(now.minusSeconds(120))).build(),
                new JWTClaimsSet.Builder(valid).notBeforeTime(Date.from(now.plusSeconds(120))).build()}) {
            assertThrows(JwtException.class, () -> decoder.decode(this.sign(key, key.id(), invalid)));
        }
    }

    private String sign(SigningKey key, String kid, JWTClaimsSet claims) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(MlDsa.ALG).type(JOSEObjectType.JWT).keyID(kid).build(), claims);
        jwt.sign(key.signer());
        return jwt.serialize();
    }
}
