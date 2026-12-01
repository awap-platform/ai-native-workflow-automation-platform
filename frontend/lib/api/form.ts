import { authFetch, authPost, authPut } from "./client";
import type {
  FormDefinitionDto,
  FormDefinitionDetailDto,
  FormSchemaVersionDto,
  SubmitFormPayload,
  FormSubmissionDto,
} from "./types";
export function createFormDefinition(name: string, schemaJson: string): Promise<FormDefinitionDto> {
  return authPost<FormDefinitionDto>("/api/v1/forms", { name, schemaJson });
}

/** Saves a new version of an existing form; the server increments `version`. */
export function updateFormDefinition(
  id: string,
  name: string,
  schemaJson: string,
): Promise<FormDefinitionDto> {
  return authPut<FormDefinitionDto>(`/api/v1/forms/${id}`, { name, schemaJson });
}

export function fetchFormDefinitions(): Promise<FormDefinitionDto[]> {
  return authFetch<FormDefinitionDto[]>("/api/v1/forms");
}

export function fetchFormDefinition(id: string): Promise<FormDefinitionDetailDto> {
  return authFetch<FormDefinitionDetailDto>(`/api/v1/forms/${id}`);
}

export function fetchFormSchemaVersion(id: string, version: number): Promise<FormSchemaVersionDto> {
  return authFetch<FormSchemaVersionDto>(
    `/api/v1/forms/${encodeURIComponent(id)}/versions/${version}`,
  );
}

export function submitForm(formId: string, payload: SubmitFormPayload): Promise<FormSubmissionDto> {
  return authPost<FormSubmissionDto>(`/api/v1/forms/${formId}/submissions`, payload);
}
