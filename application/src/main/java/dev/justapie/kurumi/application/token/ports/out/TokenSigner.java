package dev.justapie.kurumi.application.token.ports.out;

public interface TokenSigner {
    public String sign(String data);
}
