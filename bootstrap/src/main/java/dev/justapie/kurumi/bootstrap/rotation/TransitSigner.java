package dev.justapie.kurumi.bootstrap.rotation;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.impl.BaseJWSProvider;
import com.nimbusds.jose.util.Base64URL;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

final class TransitSigner extends BaseJWSProvider implements JWSSigner {
    private final RotatingDataSource sessions;
    private final String path;
    private final int version;

    TransitSigner(RotatingDataSource sessions, String key, int version) {
        super(Set.of(JWSAlgorithm.RS256));
        if (!key.matches("[A-Za-z0-9_-]+") || version < 1) {
            throw new IllegalArgumentException("Invalid Transit signing key name or version");
        }
        this.sessions = sessions;
        this.path = "transit/sign/" + key + "/sha2-256";
        this.version = version;
    }

    @Override
    public Base64URL sign(JWSHeader header, byte[] signingInput) throws JOSEException {
        if (!JWSAlgorithm.RS256.equals(header.getAlgorithm())) throw new JOSEException("Expected RS256");
        var response = sessions.withVault(vault -> vault.write(path, Map.of(
                "input", Base64.getEncoder().encodeToString(signingInput),
                "signature_algorithm", "pkcs1v15", "key_version", version)));
        String prefix = "vault:v" + version + ":";
        if (response == null || !(response.getRequiredData().get("signature") instanceof String signature)
                || !signature.startsWith(prefix) || signature.length() == prefix.length()) {
            throw new JOSEException("Missing or unexpected Transit signature version");
        }
        try {
            return Base64URL.encode(Base64.getDecoder().decode(signature.substring(prefix.length())));
        } catch (IllegalArgumentException e) {
            throw new JOSEException("Invalid Transit signature encoding", e);
        }
    }
}
