package dev.justapie.kurumi.application.token.ports.in;

public interface TokenSigner {
    Byte sign(byte[] signData, int version);
}
