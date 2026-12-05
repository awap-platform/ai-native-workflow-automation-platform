package com.awap.identity.interfaces.dto;

import com.awap.identity.interfaces.validation.ValidPassword;

/**
 * Request to accept an invitation; fields are optional for existing users.
 *
 * <p>The password is checked against the server-side policy when it is present (issue #422); a
 * blank value passes the constraint and is rejected by the use case only where a password is
 * required.
 */
public record AcceptInvitationRequest(String fullName, @ValidPassword String password) {}
