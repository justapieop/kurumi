package dev.justapie.kurumi.infrastructure.security;

import com.nimbusds.jose.JWSSigner;

public record SigningKey(String id, JWSSigner signer) {}
