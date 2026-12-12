package dev.justapie.kurumi.infrastructure.common.security;

import com.nimbusds.jose.util.Base64URL;
import dev.justapie.kurumi.application.token.ports.out.TokenSigner;
import dev.justapie.kurumi.infrastructure.adapter.token.out.jwt.JwtTokenSigner;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Duration;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
public class TokenSigning {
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
        return new JwtTokenSigner(keys.current(), issuer, ttl);
    }
}
