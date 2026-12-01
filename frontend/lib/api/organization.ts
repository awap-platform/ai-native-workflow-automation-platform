import { authFetch } from "./client";
import type { CompanyDto, CompanyTreeDto } from "./types";
export function listCompanies(): Promise<CompanyDto[]> {
  return authFetch<CompanyDto[]>("/api/v1/organizations/companies");
}

export function fetchOrganizationTree(): Promise<CompanyTreeDto[]> {
  return authFetch<CompanyTreeDto[]>("/api/v1/organizations/tree");
}
