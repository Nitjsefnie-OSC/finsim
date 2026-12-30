// @vitest-environment jsdom
import { cleanup, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { renderWithProviders } from "@/test/renderWithProviders";
import { FaultsView } from "./FaultsView";

const { api } = vi.hoisted(() => ({
  api: {
    listFaults: vi.fn(),
    listInstitutions: vi.fn(),
    addFault: vi.fn(),
    deleteFault: vi.fn(),
    clearFaults: vi.fn(),
  },
}));

vi.mock("@/api/client", () => ({
  createFinSimApi: () => api,
  getStoredOperatorToken: () => null,
}));

beforeEach(() => {
  vi.clearAllMocks();
  api.listFaults.mockResolvedValue([]);
  api.listInstitutions.mockResolvedValue([{ id: "bank-a" }, { id: "bank-b" }]);
  api.addFault.mockResolvedValue({ faultId: "fault-new" });
  api.deleteFault.mockResolvedValue(undefined);
  api.clearFaults.mockResolvedValue(undefined);
});

afterEach(() => cleanup());

describe("FaultsView", () => {
  it("adds and removes a fault rule", async () => {
    const user = userEvent.setup();
    api.listFaults.mockResolvedValueOnce([]).mockResolvedValueOnce([
      { faultId: "fault-new", target: "bank-b", type: "TIMEOUT", times: 1, probability: 1 },
    ]);
    renderWithProviders(<FaultsView mode="live" />);

    await user.click(screen.getByRole("button", { name: "Inject Fault Rule" }));
    await waitFor(() =>
      expect(api.addFault).toHaveBeenCalledWith(
        expect.objectContaining({ target: "bank-b", type: "TIMEOUT", times: 1 }),
      ),
    );
    await user.click(await screen.findByRole("button", { name: "Remove" }));
    expect(api.deleteFault).toHaveBeenCalledWith("fault-new");
  });

  it.each([
    ["9007199254740992", "one above the safe range"],
    ["-9007199254740992", "one below the safe range"],
    ["9007199254740993", "an integer that Number() rounds"],
    ["1.0000000000000001", "a fraction that Number() rounds to 1"],
    ["42.0", "a decimal point"],
    ["1e3", "an exponent"],
    ["1-2", "text that isn't a number, which a number input reports as empty"],
  ])("rejects the seed %s before posting: %s", async (text) => {
    const user = userEvent.setup();
    renderWithProviders(<FaultsView mode="live" />);

    await user.type(screen.getByLabelText(/PRNG Seed/), text);
    await user.click(screen.getByRole("button", { name: "Inject Fault Rule" }));

    await waitFor(() => expect(screen.queryByRole("alert")).toHaveTextContent("safe range"));
    expect(screen.getByRole("alert")).toHaveTextContent(`"${text}"`);
    expect(api.addFault).not.toHaveBeenCalled();
  });

  it.each([
    ["9007199254740991", 9007199254740991],
    ["-9007199254740991", -9007199254740991],
    ["0", 0],
    ["  42 ", 42],
    ["", undefined],
  ])("posts the seed %j as it was typed", async (text, seed) => {
    const user = userEvent.setup();
    renderWithProviders(<FaultsView mode="live" />);

    if (text) await user.type(screen.getByLabelText(/PRNG Seed/), text);
    await user.click(screen.getByRole("button", { name: "Inject Fault Rule" }));

    await waitFor(() => expect(api.addFault).toHaveBeenCalledOnce());
    expect(api.addFault.mock.calls[0]?.[0].seed).toBe(seed);
  });

  it("clears successfully when a single-use fault expires after the list was loaded", async () => {
    const user = userEvent.setup();
    let serverFaults = [
      { faultId: "single-use", target: "bank-b", type: "TIMEOUT" as const, times: 1 },
    ];
    let releaseClear: (() => void) | undefined;
    api.listFaults.mockImplementation(async () => serverFaults);
    api.clearFaults.mockImplementationOnce(
      () => new Promise<void>((resolve) => { releaseClear = resolve; }),
    );
    renderWithProviders(<FaultsView mode="live" />);

    await user.click(await screen.findByRole("button", { name: "Clear All" }));
    await waitFor(() => expect(api.clearFaults).toHaveBeenCalledOnce());
    // The one-shot fault may be consumed while this view still displays its cached rule.
    serverFaults = [];
    releaseClear?.();
    expect(await screen.findByText(/No active faults/)).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });
});
