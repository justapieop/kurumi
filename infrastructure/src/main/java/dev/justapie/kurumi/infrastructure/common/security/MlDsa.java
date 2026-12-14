package dev.justapie.kurumi.infrastructure.common.security;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.impl.BaseJWSProvider;
import com.nimbusds.jose.proc.*;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.security.*;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.springframework.security.oauth2.jwt.*;

/** Adapts Nimbus JOSE to the Java 25 implementation of RFC 9964. */
public final class MlDsa {
    public static final JWSAlgorithm ALG = new JWSAlgorithm("ML-DSA-65");

    private MlDsa() {}

    public static JWSSigner signer(PrivateKey key) {
        return new LocalSigner(key);
    }

    private static final class LocalSigner extends BaseJWSProvider implements JWSSigner {
        private final PrivateKey key;

        private LocalSigner(PrivateKey key) {
            super(Set.of(ALG));
            this.key = key;
        }

        public Base64URL sign(JWSHeader header, byte[] input) throws JOSEException {
            try {
                var signature = Signature.getInstance(ALG.getName());
                signature.initSign(this.key);
                signature.update(input);
                return Base64URL.encode(signature.sign());
            } catch (GeneralSecurityException e) {
                throw new JOSEException("ML-DSA signing failed", e);
            }
        }
    }

    private static final class Verifier extends BaseJWSProvider implements JWSVerifier {
        private final PublicKey key;

        private Verifier(PublicKey key) {
            super(Set.of(ALG));
            this.key = key;
        }

        public boolean verify(JWSHeader header, byte[] input, Base64URL encoded) throws JOSEException {
            try {
                var signature = Signature.getInstance(ALG.getName());
                signature.initVerify(this.key);
                signature.update(input);
                return signature.verify(encoded.decode());
            } catch (GeneralSecurityException e) {
                throw new JOSEException("Invalid ML-DSA signature", e);
            }
        }
    }

    private static final class Verifiers extends BaseJWSProvider implements JWSVerifierFactory {
        private Verifiers() { super(Set.of(ALG)); }

        public JWSVerifier createJWSVerifier(JWSHeader header, Key key) throws JOSEException {
            if (ALG.equals(header.getAlgorithm()) && key instanceof PublicKey pub) return new Verifier(pub);
            throw new JOSEException("Unsupported JWT verification key or algorithm");
        }
    }

    public static JwtDecoder decoder(Function<String, PublicKey> keys, String issuer) {
        var processor = new DefaultJWTProcessor<SecurityContext>();
        processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(JOSEObjectType.JWT));
        processor.setJWSKeySelector((header, context) -> {
            if (!ALG.equals(header.getAlgorithm()) || header.getKeyID() == null
                    || header.getCriticalParams() != null || !header.isBase64URLEncodePayload()) return List.of();
            var key = keys.apply(header.getKeyID());
            return key == null ? List.of() : List.of(key);
        });
        processor.setJWSVerifierFactory(new Verifiers());
        processor.setJWTClaimsSetVerifier((claims, context) -> {}); // Spring validators below own claim validation.
        var decoder = new NimbusJwtDecoder(processor);
        var time = new JwtTimestampValidator();
        time.setAllowEmptyExpiryClaim(false);
        decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(time, new JwtIssuerValidator(issuer)));
        return decoder;
    }
}
