package com.awap.identity.interfaces.dto;

/**
 * Optional request body carrying a refresh token for rotation or logout. The cookie is the primary
 * transport; the body is a backwards-compatible fallback, so an empty JSON object is valid when the
 * HttpOnly cookie is present. {@code AuthController} rejects a missing token with 401.
 */
public record RefreshRequest(String refreshToken) {}
