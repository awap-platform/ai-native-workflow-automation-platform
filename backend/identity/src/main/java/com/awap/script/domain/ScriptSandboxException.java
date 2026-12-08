package com.awap.script.domain;

/** Raised when a sandboxed script is rejected, fails or exceeds the timeout. */
public class ScriptSandboxException extends RuntimeException {

  /** Why the sandbox stopped the evaluation; drives the metric outcome and the HTTP mapping. */
  public enum Kind {
    /** The script is invalid, failed or produced an unusable result. */
    FAILURE,
    /** The evaluation exceeded {@code awap.script.timeout-ms}. */
    TIMEOUT,
    /** The worker observed its interrupt flag and stopped cooperatively. */
    INTERRUPTED,
    /** The sandbox is already running the maximum number of concurrent scripts. */
    REJECTED
  }

  private final Kind kind;

  public ScriptSandboxException(String message) {
    this(message, Kind.FAILURE);
  }

  public ScriptSandboxException(String message, Kind kind) {
    super(message);
    this.kind = kind == null ? Kind.FAILURE : kind;
  }

  public Kind kind() {
    return kind;
  }

  public boolean isTimeout() {
    return kind == Kind.TIMEOUT;
  }

  public boolean isInterrupted() {
    return kind == Kind.INTERRUPTED;
  }

  public boolean isRejected() {
    return kind == Kind.REJECTED;
  }
}
