package dev.justapie.kurumi.infrastructure.common.openbao;

import com.nimbusds.jose.JOSEException;
import dev.justapie.kurumi.infrastructure.common.security.MlDsa;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.impl.BaseJWSProvider;
import com.nimbusds.jose.util.Base64URL;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

public final class TransitSigner extends BaseJWSProvider implements JWSSigner {
    private final RotatingDataSource sessions;
    private final String path;
    private final int version;

    public TransitSigner(RotatingDataSource sessions, String key, int version) {
        super(Set.of(MlDsa.ALG));
        if (!key.matches("[A-Za-z0-9_-]+") || version < 1) {
            throw new IllegalArgumentException("Invalid Transit signing key name or version");
        }
        this.sessions = sessions;
        this.path = "transit/sign/" + key;
        this.version = version;
    }

    @Override
    public Base64URL sign(JWSHeader header, byte[] signingInput) throws JOSEException {
        if (!MlDsa.ALG.equals(header.getAlgorithm())) throw new JOSEException("Expected ML-DSA-65");
        var response = this.sessions.withVault(vault -> vault.write(this.path, Map.of(
                "input", Base64.getEncoder().encodeToString(signingInput),
                "key_version", this.version)));
        String prefix = "vault:v" + this.version + ":";
        if (response == null || !(response.getRequiredData().get("signature") instanceof String signature)
                || !signature.startsWith(prefix) || signature.length() == prefix.length()) {
            throw new JOSEException("Missing or unexpected Transit signature version");
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(signature.substring(prefix.length()));
            if (bytes.length != 3309) throw new JOSEException("Unexpected ML-DSA-65 signature length");
            return Base64URL.encode(bytes);
        } catch (IllegalArgumentException e) {
            throw new JOSEException("Invalid Transit signature encoding", e);
        }
    }
}
