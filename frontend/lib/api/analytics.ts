import { apiBase, authFetch } from "./client";
import type {
  AnalyticsAggregateDto,
  AnalyticsDashboardDto,
  AnalyticsDashboardParams,
  AnalyticsOverviewDto,
  AnalyticsDrilldownDto,
  AnalyticsDrilldownParams,
} from "./types";
export function fetchAnalyticsSummary(
  from?: string,
  to?: string,
): Promise<AnalyticsAggregateDto[]> {
  const params = new URLSearchParams();
  if (from) {
    params.set("from", from);
  }
  if (to) {
    params.set("to", to);
  }
  const query = params.toString();
  return authFetch<AnalyticsAggregateDto[]>(`/api/v1/analytics/summary${query ? `?${query}` : ""}`);
}

/** Advanced dashboard aggregations; every value comes from the backend contract. */
export function fetchAnalyticsDashboard(
  params: AnalyticsDashboardParams = {},
): Promise<AnalyticsDashboardDto> {
  const search = new URLSearchParams();
  if (params.from) {
    search.set("from", params.from);
  }
  if (params.to) {
    search.set("to", params.to);
  }
  if (params.granularity) {
    search.set("granularity", params.granularity);
  }
  if (params.groupBy) {
    search.set("groupBy", params.groupBy);
  }
  if (params.limit !== undefined) {
    search.set("limit", String(params.limit));
  }
  const query = search.toString();
  return authFetch<AnalyticsDashboardDto>(`/api/v1/analytics/dashboard${query ? `?${query}` : ""}`);
}

function analyticsQuery(params: AnalyticsDashboardParams = {}): string {
  const search = new URLSearchParams();
  if (params.from) {
    search.set("from", params.from);
  }
  if (params.to) {
    search.set("to", params.to);
  }
  if (params.granularity) {
    search.set("granularity", params.granularity);
  }
  if (params.groupBy) {
    search.set("groupBy", params.groupBy);
  }
  if (params.limit !== undefined) {
    search.set("limit", String(params.limit));
  }
  return search.toString();
}

/** Single analytics metric source; cards, chart and totals all read this projection. */
export function fetchAnalyticsOverview(
  params: AnalyticsDashboardParams = {},
): Promise<AnalyticsOverviewDto> {
  const query = analyticsQuery(params);
  return authFetch<AnalyticsOverviewDto>(`/api/v1/analytics/overview${query ? `?${query}` : ""}`);
}

export function fetchAnalyticsDrilldown(
  params: AnalyticsDrilldownParams = {},
): Promise<AnalyticsDrilldownDto> {
  const search = new URLSearchParams(analyticsQuery(params));
  if (params.eventType) {
    search.set("eventType", params.eventType);
  }
  if (params.page !== undefined) {
    search.set("page", String(params.page));
  }
  if (params.size !== undefined) {
    search.set("size", String(params.size));
  }
  const query = search.toString();
  return authFetch<AnalyticsDrilldownDto>(`/api/v1/analytics/drilldown${query ? `?${query}` : ""}`);
}

export function analyticsExportUrl(params: AnalyticsDashboardParams = {}): string {
  const query = analyticsQuery(params);
  return `${apiBase()}/api/v1/analytics/export${query ? `?${query}` : ""}`;
}

export function adminAuditExportUrl(tenantId?: string, from?: string, to?: string): string {
  const params = new URLSearchParams();
  if (tenantId) {
    params.set("tenantId", tenantId);
  }
  if (from) {
    params.set("from", from);
  }
  if (to) {
    params.set("to", to);
  }
  const query = params.toString();
  return `${apiBase()}/api/v1/admin/audit/export${query ? `?${query}` : ""}`;
}
