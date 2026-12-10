package dev.justapie.kurumi.application.token.ports.in;

public interface TokenSigner {
    String sign(String data);
}
