import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  createChatDestination,
  deleteChatDestination,
  listChatDestinations,
  testChatDestination,
  testChatDestinationConnection,
  toggleChatDestination,
  type ChatDestinationPayload,
} from "../api";
import { queryKeys } from "../queryKeys";

export function useChatDestinations(enabled = true) {
  return useQuery({
    queryKey: queryKeys.chatDestinations.all,
    queryFn: listChatDestinations,
    enabled,
  });
}

function useInvalidateChatDestinations() {
  const queryClient = useQueryClient();
  return () => queryClient.invalidateQueries({ queryKey: queryKeys.chatDestinations.all });
}

export function useCreateChatDestination() {
  const invalidate = useInvalidateChatDestinations();
  return useMutation({
    mutationFn: (payload: ChatDestinationPayload) => createChatDestination(payload),
    onSuccess: () => invalidate(),
  });
}

export function useToggleChatDestination() {
  const invalidate = useInvalidateChatDestinations();
  return useMutation({
    mutationFn: (id: string) => toggleChatDestination(id),
    onSuccess: () => invalidate(),
  });
}

export function useDeleteChatDestination() {
  const invalidate = useInvalidateChatDestinations();
  return useMutation({
    mutationFn: (id: string) => deleteChatDestination(id),
    onSuccess: () => invalidate(),
  });
}

export function useTestChatDestination() {
  return useMutation({
    mutationFn: (id: string) => testChatDestination(id),
  });
}

export function useTestChatDestinationConnection() {
  return useMutation({
    mutationFn: (payload: { channel: string; webhookUrl: string }) =>
      testChatDestinationConnection(payload),
  });
}
