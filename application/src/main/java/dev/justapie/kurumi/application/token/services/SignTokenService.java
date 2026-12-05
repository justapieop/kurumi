package dev.justapie.kurumi.application.token.services;

import dev.justapie.kurumi.application.token.ports.in.TokenSigner;
import dev.justapie.kurumi.application.token.ports.out.SignTokenUseCase;
import lombok.AllArgsConstructor;

@AllArgsConstructor
public class SignTokenService implements SignTokenUseCase {
    private final TokenSigner tokenSigner;

    @Override
    public String signToken(String data) {
        //byte[] signedBytes = this.tokenSigner.sign(Byte.parseByte(data));
        return "";
    }
}
