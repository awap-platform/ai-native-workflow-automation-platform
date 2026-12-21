import type { NextConfig } from "next";

// The Content-Security-Policy is generated per request with a nonce in
// `proxy.ts` (issue #183). Only the static security headers live here so a
// nonce-less CSP can never leak from the config.
const securityHeaders = [
  { key: "X-Content-Type-Options", value: "nosniff" },
  { key: "Strict-Transport-Security", value: "max-age=63072000; includeSubDomains" },
  { key: "X-Frame-Options", value: "DENY" },
  { key: "Referrer-Policy", value: "strict-origin-when-cross-origin" },
  { key: "Permissions-Policy", value: "camera=(), microphone=(), geolocation=()" },
];

const nextConfig: NextConfig = {
  cacheComponents: true,
  partialPrefetching: true,
  turbopack: {
    rules: {
      "*.css": {
        loaders: ["@tailwindcss/turbopack"],
        as: "*.css",
      },
    },
  },
  async headers() {
    return [
      {
        source: "/(.*)",
        headers: securityHeaders,
      },
    ];
  },
  // Issue 623: the backend builds its OIDC callback, SAML ACS and post-login URLs from
  // `awap.public-base-url`, which is the browser origin. Proxying the SSO auth paths keeps that
  // origin the same as the app in the E2E Compose stack, where the API runs on its own port.
  // API_PROXY_TARGET is set to http://backend:8080 when the frontend image is built.
  async rewrites() {
    const target = process.env.API_PROXY_TARGET ?? "http://localhost:8080";
    return [
      {
        source: "/api/v1/auth/sso/:path*",
        destination: `${target}/api/v1/auth/sso/:path*`,
      },
    ];
  },
};

export default nextConfig;
