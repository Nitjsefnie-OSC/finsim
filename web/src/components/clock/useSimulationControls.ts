import { type QueryKey, useMutation, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { ApiClientError } from "@/api/client";
import { useFinSimApi } from "@/api/FinSimApiContext";
import type { SimulationSnapshot, SimulationStatus, SimulationTransition } from "@/api/types";
import { useToast } from "@/components/shared/Toast";
import { mutationNetworkMode } from "@/lib/mutationNetworkMode";
import { formatVirtualTimestampCompact } from "./virtualClockUtils";

/** What was current when a request was sent. Its answer can come after a change of any of it. */
export interface RequestScope {
  isCurrentScope: () => boolean;
  clockKey: QueryKey;
}

interface SimulationControlsOptions extends RequestScope {
  /** Runs right after the Demo engine took over a snapshot, before another change can report to a view. */
  onDemoRestored?: () => void;
  onStart: () => void;
  onFailure: (error: unknown, message: string, sentIn: RequestScope | undefined) => Promise<void>;
}

/** One saved in this tab, or one known by its ID alone, which then stands for its name. */
export type RestorableSnapshot = Pick<SimulationSnapshot, "snapshotId" | "name">;

function describeFailure(what: string, error: unknown): string {
  return error instanceof ApiClientError
    ? `Could not ${what}: ${error.message}`
    : `No answer to the request to ${what}. It may have been applied.`;
}

/**
 * Saves and restores snapshots and resets a Live simulation. The API has no list of snapshots, so this keeps
 * those saved in this tab, by server. It belongs into a component that outlives the panel.
 */
export function useSimulationControls({
  isCurrentScope,
  clockKey,
  onDemoRestored,
  onStart,
  onFailure,
}: SimulationControlsOptions) {
  const { api, mode, apiBaseUrl } = useFinSimApi();
  const queryClient = useQueryClient();
  const { showToast } = useToast();
  const connection = mode === "demo" ? "demo" : `live ${apiBaseUrl}`;
  const [saved, setSaved] = useState<{ connection: string; snapshot: SimulationSnapshot }[]>([]);
  const [name, setName] = useState("");
  const [pastedId, setPastedId] = useState("");

  const scope = {
    networkMode: mutationNetworkMode(mode),
    onMutate: () => {
      onStart();
      const statusKey: QueryKey = ["simulation-status", mode, apiBaseUrl];
      return { isCurrentScope, clockKey, connection, statusKey, onDemoRestored };
    },
  };

  const saveMutation = useMutation({
    ...scope,
    mutationFn: (snapshotName: string) => api.captureSnapshot(snapshotName),
    onSuccess: (snapshot, snapshotName, context) => {
      setSaved((all) => [{ connection: context.connection, snapshot }, ...all]);
      setName((current) => (current.trim() === snapshotName ? "" : current));
      if (!context.isCurrentScope()) return;
      const at = formatVirtualTimestampCompact(snapshot.virtualTimestamp);
      showToast(`Saved snapshot "${snapshot.name}" at ${at}`, "info");
    },
    onError: (error, _name, context) =>
      onFailure(error, describeFailure("save the snapshot", error), context),
  });

  /** Starts a new run: from the snapshot, or from the baseline without one. */
  const startRunMutation = useMutation({
    ...scope,
    mutationFn: (snapshot: RestorableSnapshot | null): Promise<SimulationTransition> =>
      snapshot ? api.restoreSnapshot(snapshot.snapshotId) : api.resetSimulation(),
    onSuccess: async (transition, snapshot, context) => {
      const isCurrent = context.isCurrentScope();
      setPastedId((current) => (current.trim() === snapshot?.snapshotId ? "" : current));
      if (context.connection === "demo") {
        context.onDemoRestored?.();
      } else {
        // The answer names the new run. A status on its way can be from before it.
        await queryClient.cancelQueries({ queryKey: context.statusKey });
        queryClient.setQueryData<SimulationStatus>(
          context.statusKey,
          (status) =>
            status && {
              ...status,
              activeRunId: transition.simulationRunId,
              lifecycleStatus: transition.lifecycleStatus,
              draining: false,
            },
        );
      }
      if (!isCurrent) return;
      showToast(
        snapshot ? `Restored snapshot "${snapshot.name}"` : "Simulation reset to its baseline",
        "info",
      );
    },
    onError: (error, snapshot, context) =>
      onFailure(
        error,
        describeFailure(snapshot ? `restore "${snapshot.name}"` : "reset the simulation", error),
        context,
      ),
    onSettled: (_transition, _error, _snapshot, context) => {
      void queryClient.invalidateQueries({ queryKey: context?.statusKey });
    },
  });

  const isPending = [saveMutation, startRunMutation].some(
    (mutation) => mutation.isPending && mutation.context?.connection === connection,
  );

  return {
    snapshots: saved.filter((each) => each.connection === connection).map(({ snapshot }) => snapshot),
    name,
    setName,
    pastedId,
    setPastedId,
    isPending,
    save: () => saveMutation.mutate(name.trim()),
    restore: (snapshot: RestorableSnapshot) => startRunMutation.mutate(snapshot),
    reset: () => startRunMutation.mutate(null),
  };
}
