package com.awap.common.api;

/** Catalog of error codes in the {@code AWAP-<SERVICE>-<CODE>} format. */
public enum ErrorCode {
  GENERIC_INTERNAL_ERROR("AWAP-COMMON-0001", "An unexpected error occurred."),
  VALIDATION_FAILED("AWAP-COMMON-0002", "Request validation failed."),
  RESOURCE_NOT_FOUND("AWAP-COMMON-0003", "The requested resource was not found."),
  UNAUTHORIZED("AWAP-COMMON-0004", "Authentication is required."),
  FORBIDDEN("AWAP-COMMON-0005", "Access to the requested resource is forbidden."),
  RESOURCE_CONFLICT("AWAP-COMMON-0006", "The resource was changed by another request."),
  PAYLOAD_TOO_LARGE("AWAP-COMMON-0007", "The request payload exceeds the allowed size."),
  SCRIPT_SANDBOX_SATURATED("AWAP-COMMON-0008", "The script sandbox is at capacity."),
  INVALID_CREDENTIALS("AWAP-IDN-0001", "Invalid credentials."),
  TENANT_ALREADY_EXISTS("AWAP-IDN-0002", "A tenant with this slug already exists."),
  REFRESH_TOKEN_INVALID("AWAP-IDN-0003", "The refresh token is invalid or expired."),
  TENANT_NOT_FOUND("AWAP-IDN-0004", "The tenant was not found."),
  ACCOUNT_LOCKED("AWAP-IDN-0005", "Account is temporarily locked."),
  QUOTA_EXCEEDED("AWAP-IDN-0006", "Tenant quota exceeded."),
  USAGE_METRIC_UNKNOWN("AWAP-IDN-0007", "The usage metric is unknown."),
  USAGE_METERING_UNAVAILABLE("AWAP-IDN-0008", "Usage metering is unavailable."),
  TENANT_SLUG_INVALID("AWAP-IDN-0009", "The tenant slug does not meet the naming rules."),
  TENANT_SLUG_RESERVED("AWAP-IDN-0010", "This tenant slug is reserved."),
  TENANT_NOT_VERIFIED("AWAP-IDN-0011", "The tenant e-mail address has not been verified yet."),
  TENANT_VERIFICATION_INVALID("AWAP-IDN-0012", "The verification token is invalid or unknown."),
  TENANT_VERIFICATION_EXPIRED("AWAP-IDN-0013", "The verification token has expired."),
  TENANT_VERIFICATION_USED("AWAP-IDN-0014", "The verification token has already been used."),
  TENANT_VERIFICATION_THROTTLED(
      "AWAP-IDN-0015", "A verification e-mail was sent recently. Retry later."),
  TENANT_SIGNUP_PROOF_REQUIRED("AWAP-IDN-0016", "The signup proof-of-work is missing or invalid."),
  TENANT_SIGNUP_EMAIL_TAKEN("AWAP-IDN-0017", "The admin e-mail address is already registered."),
  TENANT_SIGNUP_RATE_LIMITED("AWAP-IDN-0018", "Too many signup attempts. Retry later."),
  SSO_PROVIDER_NOT_FOUND("AWAP-IDN-0019", "The SSO provider was not found."),
  SSO_PROVIDER_INVALID("AWAP-IDN-0020", "The SSO provider configuration is invalid."),
  SSO_STATE_INVALID("AWAP-IDN-0021", "The SSO sign-in request is invalid or expired."),
  SSO_TOKEN_INVALID("AWAP-IDN-0022", "The identity provider token is invalid."),
  SSO_ASSERTION_INVALID("AWAP-IDN-0023", "The SAML assertion is invalid."),
  SSO_ASSERTION_REPLAYED("AWAP-IDN-0024", "The SAML assertion was already used."),
  SSO_IDP_UNAVAILABLE("AWAP-IDN-0025", "The identity provider is unavailable."),
  SSO_PROVIDER_MISCONFIGURED("AWAP-IDN-0026", "The SSO provider credential is not configured."),
  DATA_SUBJECT_REQUEST_RATE_LIMITED(
      "AWAP-IDN-0027", "Too many data subject request actions. Retry later."),
  TENANT_DELETION_PENDING("AWAP-IDN-0028", "This tenant is pending deletion."),
  WORKFLOW_INVALID_DEFINITION("AWAP-ENG-0001", "The workflow definition is invalid."),
  WORKFLOW_NOT_PUBLISHED("AWAP-ENG-0002", "The workflow definition is not published."),
  WORKFLOW_STATE_CONFLICT("AWAP-ENG-0003", "The workflow state transition is not allowed."),
  REPLAY_DIVERGENCE(
      "AWAP-ENG-0004", "The replayed execution log diverges from the persisted state."),
  REPLAY_CONFLICT("AWAP-ENG-0005", "A replay is already running for this workflow instance."),
  REPLAY_LOG_TOO_LARGE("AWAP-ENG-0006", "The execution log exceeds the replay row limit."),
  REPLAY_TIMEOUT("AWAP-ENG-0007", "The execution log replay exceeded its time budget."),
  REPLAY_LOG_UNAVAILABLE("AWAP-ENG-0008", "The execution log could not be read for replay."),
  WORKFLOW_VERSION_INVALID("AWAP-ENG-0009", "The workflow version is invalid."),
  WORKFLOW_VERSION_NOT_FOUND("AWAP-ENG-0010", "The workflow version was not found."),
  WORKFLOW_VERSION_NOT_PUBLISHED("AWAP-ENG-0011", "The workflow version is not published."),
  WORKFLOW_VERSION_ARCHIVED("AWAP-ENG-0012", "The workflow version is archived."),
  SAGA_NOT_FOUND("AWAP-ENG-0013", "The saga was not found."),
  SAGA_STATE_CONFLICT("AWAP-ENG-0014", "The saga state transition is not allowed."),
  SAGA_STEP_OUT_OF_ORDER("AWAP-ENG-0015", "The saga step must be compensated in reverse order."),
  TASK_NOT_FOUND("AWAP-TASK-0001", "The task was not found."),
  TASK_ACCESS_DENIED("AWAP-TASK-0002", "The task is assigned to another user."),
  TASK_STATE_CONFLICT("AWAP-TASK-0003", "The task state transition is not allowed."),
  FORM_INVALID_SCHEMA("AWAP-FORM-0001", "The form schema is invalid."),
  ORG_NOT_FOUND("AWAP-ORG-0001", "The organization resource was not found."),
  ORG_CONFLICT("AWAP-ORG-0002", "The organization resource already exists."),
  FILE_NOT_FOUND("AWAP-FILE-0001", "The file was not found."),
  FILE_SCAN_REJECTED("AWAP-FILE-0002", "The file was rejected by antivirus scanning."),
  FILE_TOO_LARGE("AWAP-FILE-0003", "The file exceeds the maximum allowed size."),
  FILE_FORMAT_UNSUPPORTED("AWAP-FILE-0004", "The file format is not supported."),
  FILE_EMPTY("AWAP-FILE-0005", "The file must not be empty."),
  FILE_SCAN_PENDING("AWAP-FILE-0006", "The file is still being scanned and cannot be downloaded."),
  FILE_SCAN_FAILED("AWAP-FILE-0007", "The antivirus scan failed; the file is not available."),
  FILE_STATE_CONFLICT("AWAP-FILE-0008", "The file is not in a state that allows this operation."),
  FILE_CHECKSUM_MISMATCH(
      "AWAP-FILE-0009", "The uploaded bytes do not match the declared SHA-256 checksum."),
  FILE_UPLOAD_INCOMPLETE(
      "AWAP-FILE-0010", "The multipart upload is missing one or more acknowledged parts.");

  private final String code;
  private final String defaultTitle;

  ErrorCode(String code, String defaultTitle) {
    this.code = code;
    this.defaultTitle = defaultTitle;
  }

  public String code() {
    return code;
  }

  public String defaultTitle() {
    return defaultTitle;
  }
}
