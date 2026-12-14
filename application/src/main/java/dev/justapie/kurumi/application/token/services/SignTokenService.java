package dev.justapie.kurumi.application.token.services;

import dev.justapie.kurumi.application.token.ports.out.TokenSigner;
import dev.justapie.kurumi.application.token.ports.in.SignTokenUseCase;
import lombok.AllArgsConstructor;

@AllArgsConstructor
public class SignTokenService implements SignTokenUseCase {
    private final TokenSigner tokenSigner;

    @Override
    public String signToken(String data) {
        return this.tokenSigner.sign(data);
    }
}
