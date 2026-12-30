import { useIsMutating } from "@tanstack/react-query";

/** The key of the mutations that resolve a transfer, in the Workbench and in Traces. Their variables have its `id`. */
export const RESOLVE_MUTATION = ["resolve-transfer"];

/** Whether a Resolve of this transfer runs, whichever view started it. */
export function useResolving(transactionId: string | undefined): boolean {
  return (
    useIsMutating({
      mutationKey: RESOLVE_MUTATION,
      predicate: ({ state }) => (state.variables as { id: string } | undefined)?.id === transactionId,
    }) > 0
  );
}
