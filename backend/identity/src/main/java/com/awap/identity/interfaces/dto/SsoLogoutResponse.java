package com.awap.identity.interfaces.dto;

/** Federated logout result: the IdP end-session URL, or an empty string when none is configured. */
public record SsoLogoutResponse(String redirectUrl) {}
