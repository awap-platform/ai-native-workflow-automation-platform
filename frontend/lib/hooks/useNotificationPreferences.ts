import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  listNotificationPreferences,
  updateNotificationPreferences,
  type NotificationPreferenceEntryDto,
} from "../api";
import { queryKeys } from "../queryKeys";

export function useNotificationPreferences(enabled = true) {
  return useQuery({
    queryKey: queryKeys.notifications.preferences(),
    queryFn: listNotificationPreferences,
    enabled,
  });
}

export function useUpdateNotificationPreferences() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (entries: NotificationPreferenceEntryDto[]) =>
      updateNotificationPreferences({ preferences: entries }),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: queryKeys.notifications.preferences() }),
  });
}
