package dev.justapie.kurumi.application.token.ports.in;

public interface TokenSigner {
    public String sign(String data);
}
