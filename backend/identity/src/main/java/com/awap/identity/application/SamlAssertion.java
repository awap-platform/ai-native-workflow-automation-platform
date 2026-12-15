package com.awap.identity.application;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Validated contents of a signed SAML assertion, already bound to an expected SP and request. */
public record SamlAssertion(
    String assertionId,
    String subject,
    String email,
    String fullName,
    Map<String, List<String>> attributes,
    Instant expiresAt) {}
