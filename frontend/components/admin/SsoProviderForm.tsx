"use client";

import { useRef, useState, type FormEvent } from "react";
import { ApiError, type SsoProviderDto, type SsoProviderInput } from "../../lib/api";
import {
  SSO_PROTOCOLS,
  SSO_ROLES,
  buildSsoProviderPayload,
  emptySsoProviderForm,
  isPrivilegedRole,
  ssoProviderFormValues,
  validateSsoProviderForm,
  withRoleMapping,
  withSsoProtocol,
  type SsoProtocol,
  type SsoProviderFormValues,
} from "../../lib/ssoProviderForm";
import { Button } from "../ui/button";
import { Checkbox, FormField, Input, Select, Textarea } from "../ui/form-controls";

interface SsoProviderFormProps {
  provider: SsoProviderDto | null;
  onSubmit: (payload: SsoProviderInput) => Promise<void>;
  onCancel: () => void;
}

/** Create or edit one tenant SSO provider. Only references are accepted for secrets. */
export default function SsoProviderForm({ provider, onSubmit, onCancel }: SsoProviderFormProps) {
  const [values, setValues] = useState<SsoProviderFormValues>(() =>
    provider ? ssoProviderFormValues(provider) : emptySsoProviderForm(),
  );
  const [errors, setErrors] = useState<string[]>([]);
  const [pending, setPending] = useState(false);
  const pendingRef = useRef(false);

  function update(patch: Partial<SsoProviderFormValues>) {
    setValues((current) => ({ ...current, ...patch }));
  }

  async function handleSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pendingRef.current) {
      return;
    }
    const problems = validateSsoProviderForm(values);
    if (problems.length > 0) {
      setErrors(problems);
      return;
    }
    pendingRef.current = true;
    setPending(true);
    setErrors([]);
    try {
      await onSubmit(buildSsoProviderPayload(values));
    } catch (cause) {
      setErrors([
        cause instanceof ApiError ? cause.message : "The provider could not be saved.",
      ]);
    } finally {
      pendingRef.current = false;
      setPending(false);
    }
  }

  return (
    <form
      className="awap-card grid gap-3"
      onSubmit={handleSubmit}
      noValidate
      data-testid="sso-provider-form"
      aria-label={provider ? `Edit ${provider.displayName}` : "New SSO provider"}
    >
      <h2 className="awap-section-title">{provider ? "Edit SSO provider" : "New SSO provider"}</h2>

      {errors.length > 0 ? (
        <div role="alert" className="awap-alert awap-alert-danger" data-testid="sso-form-error">
          <ul className="awap-list">
            {errors.map((message, index) => (
              <li key={`${index}-${message}`}>{message}</li>
            ))}
          </ul>
        </div>
      ) : null}

      <div className="grid gap-3 sm:grid-cols-2">
        <FormField id="sso-protocol" label="Protocol">
          <Select
            id="sso-protocol"
            data-testid="sso-protocol"
            value={values.protocol}
            onChange={(event) =>
              setValues((current) => withSsoProtocol(current, event.target.value as SsoProtocol))
            }
          >
            {SSO_PROTOCOLS.map((protocol) => (
              <option key={protocol} value={protocol}>
                {protocol}
              </option>
            ))}
          </Select>
        </FormField>
        <FormField id="sso-display-name" label="Display name">
          <Input
            id="sso-display-name"
            data-testid="sso-display-name"
            value={values.displayName}
            maxLength={200}
            onChange={(event) => update({ displayName: event.target.value })}
          />
        </FormField>
      </div>

      <Checkbox
        label="Enabled at sign-in"
        data-testid="sso-enabled"
        checked={values.enabled}
        onChange={(event) => update({ enabled: event.target.checked })}
      />

      {values.protocol === "OIDC" ? (
        <div className="grid gap-3 sm:grid-cols-2">
          <FormField id="sso-issuer" label="Issuer">
            <Input
              id="sso-issuer"
              data-testid="sso-issuer"
              value={values.issuer}
              placeholder="https://idp.example.com"
              onChange={(event) => update({ issuer: event.target.value })}
            />
          </FormField>
          <FormField id="sso-authorization-endpoint" label="Authorization endpoint">
            <Input
              id="sso-authorization-endpoint"
              data-testid="sso-authorization-endpoint"
              value={values.authorizationEndpoint}
              placeholder="https://idp.example.com/authorize"
              onChange={(event) => update({ authorizationEndpoint: event.target.value })}
            />
          </FormField>
          <FormField id="sso-token-endpoint" label="Token endpoint">
            <Input
              id="sso-token-endpoint"
              data-testid="sso-token-endpoint"
              value={values.tokenEndpoint}
              placeholder="https://idp.example.com/token"
              onChange={(event) => update({ tokenEndpoint: event.target.value })}
            />
          </FormField>
          <FormField id="sso-jwks-uri" label="JWKS URI">
            <Input
              id="sso-jwks-uri"
              data-testid="sso-jwks-uri"
              value={values.jwksUri}
              placeholder="https://idp.example.com/.well-known/jwks.json"
              onChange={(event) => update({ jwksUri: event.target.value })}
            />
          </FormField>
          <FormField id="sso-end-session-endpoint" label="End-session endpoint (optional)">
            <Input
              id="sso-end-session-endpoint"
              data-testid="sso-end-session-endpoint"
              value={values.endSessionEndpoint}
              placeholder="https://idp.example.com/logout"
              onChange={(event) => update({ endSessionEndpoint: event.target.value })}
            />
          </FormField>
          <FormField id="sso-client-id" label="Client ID">
            <Input
              id="sso-client-id"
              data-testid="sso-client-id"
              value={values.clientId}
              onChange={(event) => update({ clientId: event.target.value })}
            />
          </FormField>
          <FormField
            id="sso-client-secret-ref"
            label="Client secret reference"
            hint="Name of the environment or Vault property that holds the secret. Never paste the secret value."
          >
            <Input
              id="sso-client-secret-ref"
              data-testid="sso-client-secret-ref"
              value={values.clientSecretRef}
              placeholder="IDP_CLIENT_SECRET"
              autoComplete="off"
              spellCheck={false}
              onChange={(event) => update({ clientSecretRef: event.target.value })}
            />
          </FormField>
        </div>
      ) : (
        <div className="grid gap-3 sm:grid-cols-2">
          <FormField id="sso-saml-sso-url" label="SAML SSO URL">
            <Input
              id="sso-saml-sso-url"
              data-testid="sso-saml-sso-url"
              value={values.samlSsoUrl}
              placeholder="https://idp.example.com/saml/sso"
              onChange={(event) => update({ samlSsoUrl: event.target.value })}
            />
          </FormField>
          <FormField id="sso-saml-entity-id" label="SAML entity ID">
            <Input
              id="sso-saml-entity-id"
              data-testid="sso-saml-entity-id"
              value={values.samlEntityId}
              placeholder="https://idp.example.com/saml/metadata"
              onChange={(event) => update({ samlEntityId: event.target.value })}
            />
          </FormField>
          <div className="sm:col-span-2">
            <FormField id="sso-saml-certificate" label="SAML certificate PEM">
              <Textarea
                id="sso-saml-certificate"
                data-testid="sso-saml-certificate"
                rows={5}
                value={values.samlCertificatePem}
                onChange={(event) => update({ samlCertificatePem: event.target.value })}
              />
            </FormField>
          </div>
        </div>
      )}

      <div className="grid gap-3 sm:grid-cols-2">
        <FormField id="sso-role-claim" label="Role claim" hint="Claim inspected for role values. Defaults to roles.">
          <Input
            id="sso-role-claim"
            data-testid="sso-role-claim"
            value={values.roleClaim}
            onChange={(event) => update({ roleClaim: event.target.value })}
          />
        </FormField>
        <FormField id="sso-default-role" label="Default role">
          <Select
            id="sso-default-role"
            data-testid="sso-default-role"
            value={values.defaultRole}
            onChange={(event) => update({ defaultRole: event.target.value })}
          >
            {SSO_ROLES.map((role) => (
              <option key={role} value={role}>
                {role}
              </option>
            ))}
          </Select>
        </FormField>
      </div>

      {isPrivilegedRole(values.defaultRole) ? (
        <p role="alert" className="awap-alert awap-alert-warning" data-testid="sso-role-warning">
          {`The ${values.defaultRole} default role grants elevated permissions to every user this provider maps. Confirm this is intended.`}
        </p>
      ) : null}

      <fieldset className="grid gap-2">
        <legend className="awap-label">Role mappings</legend>
        <p className="text-xs awap-muted">
          Claim value to platform role. Unmapped users receive the default role.
        </p>
        {values.roleMappings.map((row, index) => (
          <div key={index} className="grid gap-2 sm:grid-cols-[1fr_1fr_auto]">
            <Input
              aria-label={`Mapping claim value ${index + 1}`}
              data-testid={`sso-mapping-key-${index}`}
              placeholder="idp-group-owners"
              value={row.key}
              onChange={(event) =>
                update({ roleMappings: withRoleMapping(values.roleMappings, index, { key: event.target.value }) })
              }
            />
            <Select
              aria-label={`Mapping role ${index + 1}`}
              data-testid={`sso-mapping-value-${index}`}
              value={row.value}
              onChange={(event) =>
                update({ roleMappings: withRoleMapping(values.roleMappings, index, { value: event.target.value }) })
              }
            >
              {SSO_ROLES.map((role) => (
                <option key={role} value={role}>
                  {role}
                </option>
              ))}
            </Select>
            <Button
              type="button"
              variant="outline"
              size="sm"
              aria-label={`Remove mapping ${index + 1}`}
              data-testid={`sso-mapping-remove-${index}`}
              onClick={() =>
                update({ roleMappings: values.roleMappings.filter((_, position) => position !== index) })
              }
            >
              Remove
            </Button>
          </div>
        ))}
        <div>
          <Button
            type="button"
            variant="outline"
            size="sm"
            data-testid="sso-add-mapping"
            onClick={() =>
              update({ roleMappings: [...values.roleMappings, { key: "", value: "EMPLOYEE" }] })
            }
          >
            Add mapping
          </Button>
        </div>
      </fieldset>

      <div className="flex gap-2">
        <Button type="submit" loading={pending} disabled={pending} data-testid="sso-form-submit">
          {pending ? "Saving…" : provider ? "Save changes" : "Create provider"}
        </Button>
        <Button type="button" variant="outline" onClick={onCancel} disabled={pending} data-testid="sso-form-cancel">
          Cancel
        </Button>
      </div>
    </form>
  );
}
