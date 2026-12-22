// Public API surface. The implementation lives in `lib/api/*`: one client
// transport module plus one module per backend domain. Keeping this barrel
// preserves the existing `@/lib/api` imports while the DTOs derive from the
// generated OpenAPI document.
export * from "./api/client";
export * from "./api/types";
export * from "./api/health";
export * from "./api/auth";
export * from "./api/sso";
export * from "./api/ssoAdmin";
export * from "./api/passwordPolicy";
export * from "./api/tasks";
export * from "./api/workflows";
export * from "./api/form";
export * from "./api/organization";
export * from "./api/documents";
export * from "./api/notifications";
export * from "./api/incidents";
export * from "./api/analytics";
export * from "./api/admin";
export * from "./api/copilot";
