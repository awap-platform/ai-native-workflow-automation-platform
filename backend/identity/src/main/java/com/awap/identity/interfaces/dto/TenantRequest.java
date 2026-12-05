package com.awap.identity.interfaces.dto;

import com.awap.identity.interfaces.validation.ValidPassword;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/** Tenant on-boarding request, including the initial tenant admin account. */
public record TenantRequest(
    @NotBlank(message = "slug is required") String slug,
    @NotBlank(message = "name is required") String name,
    @NotBlank(message = "adminEmail is required")
        @Email(message = "adminEmail must be a valid email address")
        String adminEmail,
    @NotBlank(message = "adminPassword is required") @ValidPassword String adminPassword,
    @NotBlank(message = "adminFullName is required") String adminFullName) {}
