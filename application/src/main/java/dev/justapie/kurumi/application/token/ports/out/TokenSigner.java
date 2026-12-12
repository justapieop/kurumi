package dev.justapie.kurumi.application.token.ports.out;

public interface TokenSigner {
    String sign(String data);
}
