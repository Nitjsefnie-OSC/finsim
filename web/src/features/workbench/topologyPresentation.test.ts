import { describe, expect, it } from "vitest";
import type { Institution, TransferResponse } from "@/api/types";
import {
  computeParticipantVisualState,
  describeTopology,
} from "@/features/workbench/topologyPresentation";

function makeTransfer(overrides: Partial<TransferResponse> = {}): TransferResponse {
  return {
    transactionId: "tx-self-1",
    networkId: "sandbox",
    createdAt: "2026-01-01T00:00:00Z",
    updatedAt: "2026-01-01T00:00:00Z",
    state: "COMPLETED",
    currentStage: "CREDIT_LEG",
    reasonCode: null,
    emittedBy: null,
    pendingAction: "NONE",
    needsManualReview: false,
    from: { institutionId: "bank-a", accountReference: "ACC-1" },
    to: { institutionId: "bank-a", accountReference: "ACC-2" },
    money: { amount: "100.00", currency: "USD" },
    reference: "self-transfer-test",
    stageHistory: [],
    provenance: "SYNTHETIC",
    ...overrides,
  };
}

describe("computeParticipantVisualState (self-transfers & cross-bank)", () => {
  it("renders both DEBIT OK and CREDIT OK pills and DEBIT / CREDIT label for COMPLETED self-transfer", () => {
    const tx = makeTransfer({ state: "COMPLETED", currentStage: "CREDIT_LEG" });
    const res = computeParticipantVisualState("bank-a", tx, true);

    expect(res.isSource).toBe(true);
    expect(res.isDest).toBe(true);
    expect(res.statusPills).toEqual([
      { text: "DEBIT OK", variant: "success" },
      { text: "CREDIT OK", variant: "success" },
    ]);
    expect(res.edgeLabel).toBe("DEBIT / CREDIT");
    expect(res.strokeColor).toBe("#10b981");
  });

  it("renders DEBIT OK and RESOLVED pills for resolved COMPLETED self-transfer", () => {
    const tx = makeTransfer({ state: "COMPLETED", currentStage: "RESOLUTION" });
    const res = computeParticipantVisualState("bank-a", tx, true);

    expect(res.statusPills).toEqual([
      { text: "DEBIT OK", variant: "success" },
      { text: "RESOLVED", variant: "success" },
    ]);
    expect(res.edgeLabel).toBe("DEBIT / CREDIT");
    expect(res.strokeColor).toBe("#10b981");
  });

  it("renders DEBIT OK and CREDIT TIMEOUT pills with amber stroke for UNKNOWN credit-leg self-transfer", () => {
    const tx = makeTransfer({
      state: "UNKNOWN",
      currentStage: "CREDIT_LEG",
      pendingAction: "RETRY_CREDIT",
    });
    const res = computeParticipantVisualState("bank-a", tx, true);

    expect(res.statusPills).toEqual([
      { text: "DEBIT OK", variant: "success" },
      { text: "CREDIT TIMEOUT", variant: "warning" },
    ]);
    expect(res.edgeLabel).toBe("DEBIT / CREDIT");
    expect(res.strokeColor).toBe("#f59e0b");
  });

  it("renders only DEBIT TIMEOUT pill and DEBIT label when debit leg times out on self-transfer", () => {
    const tx = makeTransfer({
      state: "UNKNOWN",
      currentStage: "debit_source",
    });
    const res = computeParticipantVisualState("bank-a", tx, true);

    expect(res.debitFailed).toBe(true);
    expect(res.statusPills).toEqual([{ text: "DEBIT TIMEOUT", variant: "warning" }]);
    expect(res.edgeLabel).toBe("DEBIT");
    expect(res.strokeColor).toBe("#f59e0b");
  });

  it("renders DEBIT REVERSED and CREDIT REJECTED with rose stroke when credit leg is REJECTED on self-transfer", () => {
    const tx = makeTransfer({
      state: "REJECTED",
      currentStage: "resolve_reversal",
      emittedBy: "DESTINATION",
      reasonCode: "AC04",
    });
    const res = computeParticipantVisualState("bank-a", tx, true);

    expect(res.statusPills).toEqual([
      { text: "DEBIT REVERSED", variant: "info" },
      { text: "CREDIT REJECTED", variant: "error" },
    ]);
    expect(res.edgeLabel).toBe("DEBIT / CREDIT");
    expect(res.strokeColor).toBe("#f43f5e");
  });

  it("renders only DEBIT REJECTED pill and DEBIT label when debit leg is REJECTED on self-transfer", () => {
    const tx = makeTransfer({
      state: "REJECTED",
      currentStage: "DEBIT_LEG",
      emittedBy: "SOURCE",
      reasonCode: "AM04",
    });
    const res = computeParticipantVisualState("bank-a", tx, true);

    expect(res.debitFailed).toBe(true);
    expect(res.statusPills).toEqual([{ text: "DEBIT REJECTED", variant: "error" }]);
    expect(res.edgeLabel).toBe("DEBIT");
    expect(res.strokeColor).toBe("#f43f5e");
  });

  it("preserves distinct DEBIT and CREDIT pills for cross-institution transfers", () => {
    const tx = makeTransfer({
      state: "UNKNOWN",
      currentStage: "CREDIT_LEG",
      from: { institutionId: "bank-a", accountReference: "ACC-1" },
      to: { institutionId: "bank-b", accountReference: "ACC-2" },
    });

    const source = computeParticipantVisualState("bank-a", tx, true);
    const dest = computeParticipantVisualState("bank-b", tx, true);

    expect(source.statusPills).toEqual([{ text: "DEBIT OK", variant: "success" }]);
    expect(source.edgeLabel).toBe("DEBIT");
    expect(source.strokeColor).toBe("#10b981");

    expect(dest.statusPills).toEqual([{ text: "CREDIT TIMEOUT", variant: "warning" }]);
    expect(dest.edgeLabel).toBe("CREDIT");
    expect(dest.strokeColor).toBe("#f59e0b");
  });
});

describe("describeTopology", () => {
  const banks = ["bank-a", "bank-b"].map((id) => ({ id }) as Institution);
  const payment = {
    transactionId: "tx-1",
    from: { institutionId: "bank-b", accountReference: "ACC-2" },
    to: { institutionId: "bank-a", accountReference: "ACC-1" },
  };
  const sent = "The FinSim Switch connects bank-a, bank-b. Transfer tx-1 is for USD 100.00 from bank-b ACC-2 to bank-a ACC-1.";

  it("names the banks when no transfer is shown", () => {
    expect(describeTopology(banks, null)).toBe(
      "The FinSim Switch connects bank-a, bank-b. No transfer is shown.",
    );
    expect(describeTopology([], null)).toBe(
      "No institutions are connected to the FinSim Switch. No transfer is shown.",
    );
  });

  it.each([
    [{ state: "COMPLETED" as const }, "State: COMPLETED. bank-b: DEBIT OK. bank-a: CREDIT OK."],
    [
      { state: "IN_PROGRESS" as const, currentStage: "debit_source" },
      "State: IN_PROGRESS. bank-b: IN PROGRESS. bank-a: IN PROGRESS.",
    ],
    [
      { state: "REJECTED" as const, currentStage: "debit_source", emittedBy: "SOURCE" as const },
      "State: REJECTED. bank-b: DEBIT REJECTED.",
    ],
    ...["REVERSAL", "resolve_reversal"].map((currentStage) => [
      { state: "REJECTED" as const, currentStage, emittedBy: "DESTINATION" as const },
      "State: REJECTED. bank-b: DEBIT REVERSED. bank-a: CREDIT REJECTED.",
    ] as const),
    ...["DEBIT_LEG", "debit_source", "query_debit", "resolve"].map((currentStage) => [
      { state: "UNKNOWN" as const, currentStage },
      "State: UNKNOWN. bank-b: DEBIT TIMEOUT. Recovery is pending: the debit at bank-b must be checked.",
    ] as const),
    ...["CREDIT_LEG", "RESOLUTION", "resolve", "resolve_credit", "query_credit"].map((currentStage) => [
      { state: "UNKNOWN" as const, currentStage, pendingAction: "RETRY_CREDIT" as const },
      "State: UNKNOWN. bank-b: DEBIT OK. bank-a: CREDIT TIMEOUT. Recovery is pending: the credit at bank-a must be confirmed.",
    ] as const),
    [
      // The debit was confirmed after its timeout, and then the credit could not be read.
      { state: "UNKNOWN" as const, currentStage: "query_credit" },
      "State: UNKNOWN. bank-b: DEBIT OK. bank-a: CREDIT TIMEOUT. Recovery is pending: the credit at bank-a must be confirmed.",
    ],
    ...["REVERSAL", "resolve", "query_reversal", "resolve_reversal"].map((currentStage) => [
      { state: "UNKNOWN" as const, currentStage, pendingAction: "REVERSE_DEBIT" as const },
      "State: UNKNOWN. bank-b: REVERSAL UNKNOWN. bank-a: CREDIT REJECTED. Recovery is pending: the debit at bank-b must be reversed.",
    ] as const),
    [
      {
        state: "UNKNOWN" as const,
        currentStage: "resolve_reversal",
        pendingAction: "REVERSE_DEBIT" as const,
        needsManualReview: true,
      },
      "State: UNKNOWN. bank-b: REVERSAL UNKNOWN. bank-a: CREDIT REJECTED. Recovery is pending: the debit at bank-b must be reversed. Manual review is needed.",
    ],
  ])("tells the direction and the legs of a transfer (%o)", (overrides, outcome) => {
    expect(describeTopology(banks, makeTransfer({ ...payment, ...overrides }))).toBe(
      `${sent} ${outcome}`,
    );
  });

  it("names both legs of a transfer within one bank once", () => {
    expect(describeTopology(banks, makeTransfer())).toContain(
      "State: COMPLETED. bank-a: DEBIT OK, CREDIT OK.",
    );
  });
});
