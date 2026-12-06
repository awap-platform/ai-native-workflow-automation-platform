package com.awap.identity.interfaces.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/** Resend a signup verification e-mail (issue #424). */
public record ResendVerificationRequest(
    @NotBlank(message = "tenant.slug.required") String slug,
    @NotBlank(message = "email.required") @Email(message = "email.invalid") String email) {}
