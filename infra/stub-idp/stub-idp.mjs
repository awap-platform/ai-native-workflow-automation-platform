#!/usr/bin/env node
// Local identity provider stub for the E2E stack (issue 623).
//
// It speaks just enough of OIDC (authorization code + PKCE, RS256 ID token, JWKS) and SAML 2.0
// (HTTP-Redirect AuthnRequest, signed HTTP-POST Response) for the browser journeys in
// frontend/e2e/sso-live.spec.ts. The RSA key and the self-signed certificate are generated at
// startup with openssl, so no private key is committed. NOT for any environment beyond the local
// Compose stack: the /control endpoints are unauthenticated on purpose.
import { execFileSync } from "node:child_process";
import { createHash, createPrivateKey, createPublicKey, randomBytes, sign } from "node:crypto";
import { existsSync, mkdirSync, readFileSync } from "node:fs";
import { createServer } from "node:http";
import { createServer as createHttpsServer } from "node:https";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { inflateRawSync } from "node:zlib";

const PORT = Number(process.env.STUB_IDP_PORT ?? 9095);
const HTTPS_PORT = Number(process.env.STUB_IDP_HTTPS_PORT ?? 9096);
const PUBLIC_URL = (process.env.STUB_IDP_PUBLIC_URL ?? "http://stub-idp:9095").replace(/\/+$/, "");
const CLIENT_ID = process.env.IDP_CLIENT_ID ?? "awap-e2e-client";
const CLIENT_SECRET = process.env.IDP_CLIENT_SECRET ?? "e2e-idp-client-secret";
const SP_ENTITY_ID = process.env.SSO_SP_ENTITY_ID ?? "awap-platform";
const OIDC_ISSUER = `${PUBLIC_URL}/oidc`;
const SAML_ENTITY_ID = `${PUBLIC_URL}/saml`;
const CERT_DIR = process.env.STUB_IDP_CERT_DIR ?? join(tmpdir(), "awap-stub-idp");

const DEFAULT_CLAIMS = {
  subject: "e2e-sso-user",
  email: "e2e.sso.user@stub-idp.test",
  name: "E2E SSO User",
  roles: ["MANAGER"],
};

function log(message) {
  process.stdout.write(`[stub-idp] ${message}\n`);
}

/* ------------------------------------------------------------------ keys */

function ensureKeyMaterial() {
  mkdirSync(CERT_DIR, { recursive: true });
  const keyPath = join(CERT_DIR, "key.pem");
  const certPath = join(CERT_DIR, "cert.pem");
  if (!existsSync(keyPath) || !existsSync(certPath)) {
    execFileSync(
      "openssl",
      [
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        keyPath,
        "-out",
        certPath,
        "-days",
        "3650",
        "-subj",
        "/CN=awap-stub-idp",
        "-addext",
        "subjectAltName=DNS:awap-stub-idp,DNS:localhost,IP:127.0.0.1",
      ],
      { stdio: "ignore" },
    );
    log("generated a fresh RSA key and self-signed certificate");
  }
  const privateKeyPem = readFileSync(keyPath, "utf8");
  const certificatePem = readFileSync(certPath, "utf8").trim();
  const certificateBase64 = certificatePem
    .replace(/-----(BEGIN|END) CERTIFICATE-----/g, "")
    .replace(/\s+/g, "");
  const privateKey = createPrivateKey(privateKeyPem);
  const publicKey = createPublicKey(privateKey);
  const publicJwk = publicKey.export({ format: "jwk" });
  return {
    privateKey,
    privateKeyPem,
    certificatePem,
    certificateBase64,
    publicJwk,
    kid: "stub-idp-1",
  };
}

const keys = ensureKeyMaterial();

/* ----------------------------------------------------------- mutable state */

const state = {
  claims: { ...DEFAULT_CLAIMS },
  tokenStatus: 200,
  samlExpired: false,
  samlInvalidSignature: false,
  samlReplay: false,
  samlIssuerOverride: null,
  lastAssertionId: null,
};

const codes = new Map();

function resetState() {
  state.claims = { ...DEFAULT_CLAIMS };
  state.tokenStatus = 200;
  state.samlExpired = false;
  state.samlInvalidSignature = false;
  state.samlReplay = false;
  state.samlIssuerOverride = null;
  state.lastAssertionId = null;
  codes.clear();
}

/* ---------------------------------------------------------------- helpers */

function base64Url(buffer) {
  return Buffer.from(buffer)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

function randomId(prefix) {
  return `_${prefix}${randomBytes(12).toString("hex")}`;
}

function isoInstant(secondsOffset) {
  return new Date(Date.now() + secondsOffset * 1000).toISOString().replace(/\.\d{3}Z$/, "Z");
}

function escapeXmlText(value) {
  return String(value).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
}

function escapeXmlAttr(value) {
  return String(value)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/"/g, "&quot;")
    .replace(/\t/g, "&#x9;")
    .replace(/\n/g, "&#xA;")
    .replace(/\r/g, "&#xD;");
}

function readBody(request) {
  return new Promise((resolve) => {
    const chunks = [];
    request.on("data", (chunk) => chunks.push(chunk));
    request.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
  });
}

function send(res, status, contentType, body) {
  res.writeHead(status, { "Content-Type": contentType, "Cache-Control": "no-store" });
  res.end(body);
}

function redirect(res, location) {
  res.writeHead(302, { Location: location, "Cache-Control": "no-store" });
  res.end();
}

/* -------------------------------------------------------------------- OIDC */

function signJwt(payload) {
  const header = base64Url(JSON.stringify({ alg: "RS256", typ: "JWT", kid: keys.kid }));
  const body = base64Url(JSON.stringify(payload));
  const signature = sign("RSA-SHA256", Buffer.from(`${header}.${body}`), keys.privateKey);
  return `${header}.${body}.${base64Url(signature)}`;
}

function jwks() {
  return {
    keys: [
      {
        kty: "RSA",
        kid: keys.kid,
        use: "sig",
        alg: "RS256",
        n: keys.publicJwk.n,
        e: keys.publicJwk.e,
      },
    ],
  };
}

function handleAuthorize(url, res) {
  const params = url.searchParams;
  const clientId = params.get("client_id");
  const redirectUri = params.get("redirect_uri");
  if (clientId !== CLIENT_ID || !redirectUri) {
    send(res, 400, "application/json", JSON.stringify({ error: "invalid_request" }));
    return;
  }
  const code = `code-${randomBytes(12).toString("hex")}`;
  codes.set(code, {
    nonce: params.get("nonce") ?? "",
    redirectUri,
    clientId,
    codeChallenge: params.get("code_challenge") ?? "",
    codeChallengeMethod: params.get("code_challenge_method") ?? "",
    claims: { ...state.claims, roles: [...state.claims.roles] },
  });
  const target = new URL(redirectUri);
  target.searchParams.set("code", code);
  target.searchParams.set("state", params.get("state") ?? "");
  redirect(res, target.toString());
}

async function handleToken(request, res) {
  const form = new URLSearchParams(await readBody(request));
  if (state.tokenStatus !== 200) {
    send(
      res,
      state.tokenStatus,
      "application/json",
      JSON.stringify({ error: "temporarily_unavailable" }),
    );
    return;
  }
  if (form.get("client_id") !== CLIENT_ID || form.get("client_secret") !== CLIENT_SECRET) {
    send(res, 401, "application/json", JSON.stringify({ error: "invalid_client" }));
    return;
  }
  const code = form.get("code") ?? "";
  const record = codes.get(code);
  codes.delete(code);
  if (!record) {
    send(res, 400, "application/json", JSON.stringify({ error: "invalid_grant" }));
    return;
  }
  if (form.get("redirect_uri") !== record.redirectUri) {
    send(res, 400, "application/json", JSON.stringify({ error: "invalid_grant" }));
    return;
  }
  const verifier = form.get("code_verifier") ?? "";
  const challenge = base64Url(createHash("sha256").update(verifier).digest());
  if (
    record.codeChallenge === "" ||
    record.codeChallengeMethod !== "S256" ||
    challenge !== record.codeChallenge
  ) {
    send(res, 400, "application/json", JSON.stringify({ error: "invalid_grant" }));
    return;
  }
  const now = Math.floor(Date.now() / 1000);
  const idToken = signJwt({
    iss: OIDC_ISSUER,
    sub: record.claims.subject,
    aud: record.clientId,
    email: record.claims.email,
    name: record.claims.name,
    nonce: record.nonce,
    iat: now,
    exp: now + 300,
    roles: record.claims.roles,
  });
  send(
    res,
    200,
    "application/json",
    JSON.stringify({
      access_token: `stub-access-${randomBytes(6).toString("hex")}`,
      token_type: "Bearer",
      expires_in: 300,
      id_token: idToken,
    }),
  );
}

/* -------------------------------------------------------------------- SAML */

function buildSamlAssertionXml({ requestId, acsUrl, issuerEntityId, claims, now, expired }) {
  const assertionId = state.samlReplay && state.lastAssertionId
    ? state.lastAssertionId
    : randomId("assert");
  const responseId = randomId("resp");
  const notBefore = isoInstant(expired ? -7200 : -60);
  const notOnOrAfter = isoInstant(expired ? -3600 : 300);
  const confirmationExpiry = isoInstant(expired ? -3600 : 300);
  const saml = "urn:oasis:names:tc:SAML:2.0:assertion";
  const samlp = "urn:oasis:names:tc:SAML:2.0:protocol";
  // Exclusive canonicalization renders the saml declaration on the first saml element (Issuer) and
  // again on the Assertion element, so the template is written in canonical form directly.
  const samlDecl = ` xmlns:saml="${saml}"`;
  const responseOpen =
    `<samlp:Response xmlns:samlp="${samlp}"` +
    ` Destination="${escapeXmlAttr(acsUrl)}" ID="${responseId}"` +
    ` InResponseTo="${escapeXmlAttr(requestId)}" IssueInstant="${now}">`;
  const body =
    `<saml:Issuer${samlDecl}>${escapeXmlText(issuerEntityId)}</saml:Issuer>` +
    `<samlp:Status><samlp:StatusCode Value="urn:oasis:names:tc:SAML:2.0:status:Success"></samlp:StatusCode></samlp:Status>` +
    `<saml:Assertion${samlDecl} ID="${assertionId}" IssueInstant="${now}" Version="2.0">` +
    `<saml:Issuer>${escapeXmlText(issuerEntityId)}</saml:Issuer>` +
    `<saml:Subject>` +
    `<saml:NameID Format="urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress">${escapeXmlText(claims.email)}</saml:NameID>` +
    `<saml:SubjectConfirmation Method="urn:oasis:names:tc:SAML:2.0:cm:bearer">` +
    `<saml:SubjectConfirmationData InResponseTo="${escapeXmlAttr(requestId)}" NotOnOrAfter="${confirmationExpiry}" Recipient="${escapeXmlAttr(acsUrl)}"></saml:SubjectConfirmationData>` +
    `</saml:SubjectConfirmation>` +
    `</saml:Subject>` +
    `<saml:Conditions NotBefore="${notBefore}" NotOnOrAfter="${notOnOrAfter}">` +
    `<saml:AudienceRestriction><saml:Audience>${escapeXmlText(SP_ENTITY_ID)}</saml:Audience></saml:AudienceRestriction>` +
    `</saml:Conditions>` +
    `<saml:AttributeStatement>` +
    `<saml:Attribute Name="email"><saml:AttributeValue>${escapeXmlText(claims.email)}</saml:AttributeValue></saml:Attribute>` +
    `<saml:Attribute Name="name"><saml:AttributeValue>${escapeXmlText(claims.name)}</saml:AttributeValue></saml:Attribute>` +
    `<saml:Attribute Name="roles">${claims.roles
      .map((role) => `<saml:AttributeValue>${escapeXmlText(role)}</saml:AttributeValue>`)
      .join("")}</saml:Attribute>` +
    `</saml:AttributeStatement>` +
    `</saml:Assertion>`;
  const responseClose = "</samlp:Response>";
  return { responseId, assertionId, responseOpen, body, responseClose, digestBase: responseOpen + body + responseClose };
}

function buildSamlResponseXml(options) {
  const built = buildSamlAssertionXml(options);
  const digest = createHash("sha256").update(built.digestBase, "utf8").digest("base64");
  const signedInfo =
    `<ds:SignedInfo xmlns:ds="http://www.w3.org/2000/09/xmldsig#">` +
    `<ds:CanonicalizationMethod Algorithm="http://www.w3.org/2001/10/xml-exc-c14n#"></ds:CanonicalizationMethod>` +
    `<ds:SignatureMethod Algorithm="http://www.w3.org/2001/04/xmldsig-more#rsa-sha256"></ds:SignatureMethod>` +
    `<ds:Reference URI="#${built.responseId}">` +
    `<ds:Transforms>` +
    `<ds:Transform Algorithm="http://www.w3.org/2000/09/xmldsig#enveloped-signature"></ds:Transform>` +
    `<ds:Transform Algorithm="http://www.w3.org/2001/10/xml-exc-c14n#"></ds:Transform>` +
    `</ds:Transforms>` +
    `<ds:DigestMethod Algorithm="http://www.w3.org/2001/04/xmlenc#sha256"></ds:DigestMethod>` +
    `<ds:DigestValue>${digest}</ds:DigestValue>` +
    `</ds:Reference>` +
    `</ds:SignedInfo>`;
  const signatureBytes = sign("RSA-SHA256", Buffer.from(signedInfo, "utf8"), keys.privateKey);
  let signatureValue = signatureBytes.toString("base64");
  if (state.samlInvalidSignature) {
    const last = signatureValue.endsWith("A") ? "B" : "A";
    signatureValue = signatureValue.slice(0, -1) + last;
  }
  const signatureXml =
    `<ds:Signature xmlns:ds="http://www.w3.org/2000/09/xmldsig#">` +
    signedInfo +
    `<ds:SignatureValue>${signatureValue}</ds:SignatureValue>` +
    `<ds:KeyInfo><ds:X509Data><ds:X509Certificate>${keys.certificateBase64}</ds:X509Certificate></ds:X509Data></ds:KeyInfo>` +
    `</ds:Signature>`;
  return {
    assertionId: built.assertionId,
    responseId: built.responseId,
    xml: built.responseOpen + signatureXml + built.body + built.responseClose,
  };
}

function samlPostForm(action, samlResponseBase64, relayState) {
  return (
    `<!doctype html><html><body><form method="post" action="${escapeXmlAttr(action)}">` +
    `<input type="hidden" name="SAMLResponse" value="${escapeXmlAttr(samlResponseBase64)}"/>` +
    `<input type="hidden" name="RelayState" value="${escapeXmlAttr(relayState)}"/>` +
    `<noscript><button type="submit">Continue</button></noscript>` +
    `<script>document.forms[0].submit();</script>` +
    `</form></body></html>`
  );
}

function handleSamlSso(url, res) {
  const encodedRequest = url.searchParams.get("SAMLRequest") ?? "";
  const relayState = url.searchParams.get("RelayState") ?? "";
  let requestXml = "";
  try {
    requestXml = inflateRawSync(Buffer.from(encodedRequest, "base64")).toString("utf8");
  } catch {
    send(res, 400, "text/plain", "Invalid SAMLRequest");
    return;
  }
  const requestId = / ID="([^"]+)"/.exec(requestXml)?.[1] ?? "";
  const acsUrl = /AssertionConsumerServiceURL="([^"]+)"/.exec(requestXml)?.[1] ?? "";
  if (!requestId || !acsUrl) {
    send(res, 400, "text/plain", "SAMLRequest is missing the request id or ACS URL");
    return;
  }
  const now = isoInstant(0);
  const built = buildSamlResponseXml({
    requestId,
    acsUrl: acsUrl.replace(/&amp;/g, "&"),
    issuerEntityId: state.samlIssuerOverride ?? SAML_ENTITY_ID,
    claims: { ...state.claims, roles: [...state.claims.roles] },
    now,
    expired: state.samlExpired,
  });
  state.lastAssertionId = built.assertionId;
  const samlResponse = Buffer.from(built.xml, "utf8").toString("base64");
  send(res, 200, "text/html; charset=utf-8", samlPostForm(acsUrl.replace(/&amp;/g, "&"), samlResponse, relayState));
}

/* ------------------------------------------------------------------- HTTP */

async function handleControl(path, request, res) {
  const raw = await readBody(request);
  const body = raw ? JSON.parse(raw) : {};
  if (path === "/control/reset") {
    resetState();
  } else if (path === "/control/claims") {
    state.claims = {
      ...state.claims,
      ...body,
      roles: Array.isArray(body.roles) ? body.roles : state.claims.roles,
    };
  } else if (path === "/control/flags") {
    if (typeof body.tokenStatus === "number") {
      state.tokenStatus = body.tokenStatus;
    }
    if (typeof body.samlExpired === "boolean") {
      state.samlExpired = body.samlExpired;
    }
    if (typeof body.samlInvalidSignature === "boolean") {
      state.samlInvalidSignature = body.samlInvalidSignature;
    }
    if (typeof body.samlReplay === "boolean") {
      state.samlReplay = body.samlReplay;
    }
    if ("samlIssuerOverride" in body) {
      state.samlIssuerOverride = body.samlIssuerOverride;
    }
  } else {
    send(res, 404, "application/json", JSON.stringify({ error: "unknown control" }));
    return;
  }
  send(res, 200, "application/json", JSON.stringify({ ok: true }));
}

const handler = async (request, res) => {
  try {
    const url = new URL(request.url ?? "/", `http://localhost:${PORT}`);
    const path = url.pathname;
    if (request.method === "GET" && path === "/health") {
      send(res, 200, "application/json", JSON.stringify({ status: "UP" }));
      return;
    }
    if (request.method === "POST" && path.startsWith("/control/")) {
      await handleControl(path, request, res);
      return;
    }
    if (request.method === "GET" && path === "/oidc/jwks") {
      send(res, 200, "application/json", JSON.stringify(jwks()));
      return;
    }
    if (request.method === "GET" && path === "/oidc/authorize") {
      handleAuthorize(url, res);
      return;
    }
    if (request.method === "POST" && path === "/oidc/token") {
      await handleToken(request, res);
      return;
    }
    if (request.method === "GET" && path === "/oidc/logout") {
      send(
        res,
        200,
        "text/html; charset=utf-8",
        "<!doctype html><html><body><h1>Signed out at the stub identity provider</h1></body></html>",
      );
      return;
    }
    if (request.method === "GET" && path === "/saml/certificate") {
      send(res, 200, "text/plain", keys.certificatePem);
      return;
    }
    if (request.method === "GET" && path === "/saml/sso") {
      handleSamlSso(url, res);
      return;
    }
    send(res, 404, "application/json", JSON.stringify({ error: "not_found", path }));
  } catch (error) {
    log(`request failed: ${error instanceof Error ? error.stack : String(error)}`);
    send(res, 500, "application/json", JSON.stringify({ error: "stub_failure" }));
  }
};

const server = createServer(handler);
// The frontend follows a federated logout only to an https end-session URL, so the browser-facing
// logout page is also served over TLS with the startup certificate (ignoreHTTPSErrors in the spec).
const secureServer = createHttpsServer(
  { key: keys.privateKeyPem, cert: keys.certificatePem },
  handler,
);

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  server.listen(PORT, () => log(`listening on ${PORT} as ${PUBLIC_URL}`));
  secureServer.listen(HTTPS_PORT, () => log(`listening on https ${HTTPS_PORT} for logout`));
}

export { HTTPS_PORT, OIDC_ISSUER, SAML_ENTITY_ID, buildSamlResponseXml, handler, jwks, signJwt };
