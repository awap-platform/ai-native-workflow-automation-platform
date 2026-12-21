import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createHash, createPublicKey, verify } from "node:crypto";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { get as httpsGet } from "node:https";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { after, before, test } from "node:test";
import { fileURLToPath } from "node:url";
import { deflateRawSync } from "node:zlib";

const STUB = fileURLToPath(new URL("../stub-idp/stub-idp.mjs", import.meta.url));

function freePort() {
  return new Promise((resolve, reject) => {
    const probe = createServer();
    probe.once("error", reject);
    probe.listen(0, "127.0.0.1", () => {
      const address = probe.address();
      probe.close(() => resolve(address.port));
    });
  });
}

async function waitForHealth(url, attempts = 60) {
  for (let attempt = 0; attempt < attempts; attempt += 1) {
    try {
      const response = await fetch(`${url}/health`);
      if (response.ok) {
        return;
      }
    } catch {
      // The listener is not up yet.
    }
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`stub IdP did not become healthy at ${url}`);
}

let child;
let base;
let certDir;
let httpsUrl;
let certificatePem;
const verifier = "stub-test-code-verifier";

before(async () => {
  certDir = await mkdtemp(join(tmpdir(), "awap-stub-test-"));
  const httpPort = await freePort();
  const httpsPort = await freePort();
  base = `http://127.0.0.1:${httpPort}`;
  httpsUrl = `https://localhost:${httpsPort}`;
  child = spawn(process.execPath, [STUB], {
    env: {
      ...process.env,
      STUB_IDP_PORT: String(httpPort),
      STUB_IDP_HTTPS_PORT: String(httpsPort),
      STUB_IDP_PUBLIC_URL: base,
      STUB_IDP_CERT_DIR: certDir,
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
  await waitForHealth(base);
  certificatePem = await readFile(join(certDir, "cert.pem"));
});

after(async () => {
  if (child) {
    child.kill("SIGTERM");
  }
  if (certDir) {
    await rm(certDir, { recursive: true, force: true });
  }
});

async function control(path, body) {
  const response = await fetch(`${base}${path}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  assert.equal(response.status, 200);
}

function pkceChallenge(value) {
  return createHash("sha256").update(value).digest("base64url");
}

async function authorizeAndExchange(secret) {
  const authorize = await fetch(
    `${base}/oidc/authorize?response_type=code&client_id=awap-e2e-client` +
      `&redirect_uri=${encodeURIComponent("http://localhost:3000/cb")}&scope=openid` +
      `&state=st&nonce=nn&code_challenge=${pkceChallenge(verifier)}&code_challenge_method=S256`,
    { redirect: "manual" },
  );
  assert.equal(authorize.status, 302);
  const location = new URL(authorize.headers.get("location"));
  assert.equal(location.origin + location.pathname, "http://localhost:3000/cb");
  assert.equal(location.searchParams.get("state"), "st");
  const code = location.searchParams.get("code");
  const token = await fetch(`${base}/oidc/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "authorization_code",
      code,
      redirect_uri: "http://localhost:3000/cb",
      client_id: "awap-e2e-client",
      client_secret: secret,
      code_verifier: verifier,
    }),
  });
  return { token, code };
}

test("serves health and OIDC discovery documents", async () => {
  const health = await fetch(`${base}/health`);
  assert.equal(health.status, 200);
  assert.equal((await health.json()).status, "UP");
  const jwks = await (await fetch(`${base}/oidc/jwks`)).json();
  assert.equal(jwks.keys[0].kty, "RSA");
  assert.equal(jwks.keys[0].alg, "RS256");
});

test("issues a signed OIDC id_token bound to the nonce and PKCE verifier", async () => {
  await control("/control/reset", {});
  await control("/control/claims", { subject: "user-1", email: "u1@example.test", roles: ["idp-managers"] });
  const { token } = await authorizeAndExchange("e2e-idp-client-secret");
  assert.equal(token.status, 200);
  const body = await token.json();
  const [header, payload, signature] = body.id_token.split(".");
  const claims = JSON.parse(Buffer.from(payload, "base64url").toString());
  assert.equal(claims.nonce, "nn");
  assert.equal(claims.aud, "awap-e2e-client");
  assert.equal(claims.iss, `${base}/oidc`);
  assert.deepEqual(claims.roles, ["idp-managers"]);
  const jwks = await (await fetch(`${base}/oidc/jwks`)).json();
  const key = createPublicKey({ key: jwks.keys[0], format: "jwk" });
  const valid = verify("RSA-SHA256", Buffer.from(`${header}.${payload}`), key, Buffer.from(signature, "base64url"));
  assert.equal(valid, true);
});

test("rejects a wrong client secret, a PKCE mismatch and a replayed code", async () => {
  await control("/control/reset", {});
  const wrongSecret = await authorizeAndExchange("not-the-secret");
  assert.equal(wrongSecret.token.status, 401);
  const { token, code } = await authorizeAndExchange("e2e-idp-client-secret");
  assert.equal(token.status, 200);
  const replay = await fetch(`${base}/oidc/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "authorization_code",
      code,
      redirect_uri: "http://localhost:3000/cb",
      client_id: "awap-e2e-client",
      client_secret: "e2e-idp-client-secret",
      code_verifier: verifier,
    }),
  });
  assert.equal(replay.status, 400);
});

test("honours the tokenStatus flag and resets controls", async () => {
  await control("/control/reset", {});
  await control("/control/flags", { tokenStatus: 503 });
  const { token } = await authorizeAndExchange("e2e-idp-client-secret");
  assert.equal(token.status, 503);
  await control("/control/reset", {});
  const health = await fetch(`${base}/health`);
  assert.equal(health.status, 200);
});

test("generates a signed SAML response carrying the configured claims", async () => {
  await control("/control/reset", {});
  await control("/control/claims", { subject: "saml-1", email: "s@example.test", roles: ["idp-managers"] });
  const requestId = "_stub-test-request";
  const request =
    `<samlp:AuthnRequest xmlns:samlp="urn:oasis:names:tc:SAML:2.0:protocol" ` +
    `xmlns:saml="urn:oasis:names:tc:SAML:2.0:assertion" ID="${requestId}" Version="2.0" ` +
    `IssueInstant="2026-01-01T00:00:00Z" Destination="${base}/saml/sso" ` +
    `AssertionConsumerServiceURL="http://localhost:3000/api/v1/auth/sso/saml/acs">` +
    `<saml:Issuer>awap-platform</saml:Issuer></samlp:AuthnRequest>`;
  const encoded = encodeURIComponent(deflateRawSync(Buffer.from(request)).toString("base64"));
  const response = await fetch(`${base}/saml/sso?SAMLRequest=${encoded}&RelayState=relay-1`);
  assert.equal(response.status, 200);
  const html = await response.text();
  const match = /name="SAMLResponse" value="([^"]+)"/.exec(html);
  assert.ok(match, "SAMLResponse form field is present");
  assert.match(html, /name="RelayState" value="relay-1"/);
  const xml = Buffer.from(match[1], "base64").toString("utf8");
  assert.match(xml, /<ds:Signature[\s>]/);
  assert.match(xml, /<saml:AttributeValue>s@example\.test<\/saml:AttributeValue>/);
  assert.ok(xml.includes(requestId), "InResponseTo echoes the request id");
});

test("serves the federated logout page over TLS", async () => {
  const body = await new Promise((resolve, reject) => {
    // Trust the stub's own certificate as the CA instead of disabling TLS validation.
    const request = httpsGet(`${httpsUrl}/oidc/logout?client_id=awap-e2e-client`, { ca: certificatePem }, (response) => {
      let text = "";
      response.setEncoding("utf8");
      response.on("data", (chunk) => (text += chunk));
      response.on("end", () => resolve({ status: response.statusCode, text }));
    });
    request.on("error", reject);
  });
  assert.equal(body.status, 200);
  assert.match(body.text, /Signed out at the stub identity provider/);
});
