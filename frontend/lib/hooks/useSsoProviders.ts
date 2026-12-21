"use client";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  createSsoProvider,
  deleteSsoProvider,
  listSsoProviders,
  updateSsoProvider,
  type SsoProviderInput,
} from "../api";
import { queryKeys } from "../queryKeys";

/** Tenant SSO provider list; disabled until the caller is confirmed to hold an admin role. */
export function useSsoProviders(enabled: boolean) {
  return useQuery({
    queryKey: queryKeys.admin.ssoProviders(),
    queryFn: listSsoProviders,
    enabled,
  });
}

export function useCreateSsoProvider() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (payload: SsoProviderInput) => createSsoProvider(payload),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: queryKeys.admin.ssoProviders() }),
  });
}

export function useUpdateSsoProvider() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (variables: { providerId: string; payload: SsoProviderInput }) =>
      updateSsoProvider(variables.providerId, variables.payload),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: queryKeys.admin.ssoProviders() }),
  });
}

export function useDeleteSsoProvider() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (providerId: string) => deleteSsoProvider(providerId),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: queryKeys.admin.ssoProviders() }),
  });
}
