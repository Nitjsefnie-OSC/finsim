package io.github.mhnuk2007.finsim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import io.github.mhnuk2007.finsim.core.Transfer;
import io.github.mhnuk2007.finsim.core.TransferState;
import io.github.mhnuk2007.finsim.faults.FaultRuleDto;
import io.github.mhnuk2007.finsim.faults.FaultService;
import io.github.mhnuk2007.finsim.registry.Capability;
import io.github.mhnuk2007.finsim.registry.InstitutionType;
import io.github.mhnuk2007.finsim.registry.RegisterInstitution;
import io.github.mhnuk2007.finsim.registry.Registry;
import io.github.mhnuk2007.finsim.sim.FaultBehavior;
import io.github.mhnuk2007.finsim.sim.FaultType;
import io.github.mhnuk2007.finsim.transfer.AtmWithdrawalDtos.AtmWithdrawalRequest;
import io.github.mhnuk2007.finsim.transfer.AtmWithdrawalService;
import io.github.mhnuk2007.finsim.transfer.TransferDtos.AccountRefDto;
import io.github.mhnuk2007.finsim.transfer.TransferDtos.CreateTransferRequest;
import io.github.mhnuk2007.finsim.transfer.TransferDtos.MoneyDto;
import io.github.mhnuk2007.finsim.transfer.TransferService;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmCallOutcome;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.PaymentCallOutcome;
import io.github.mhnuk2007.finsim.transfer.internal.TransferPersistenceHelper;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Issue #99: a fault count stays used only when the state that the fault led to is saved. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class FaultCountPersistenceTests {

  private static final String ATM = "atm-fault-count";
  private static final String ATM_URL = "http://localhost:9015";

  @MockitoBean ParticipantClient participantClient;
  @MockitoSpyBean TransferPersistenceHelper persistence;
  @Autowired FaultService faults;
  @Autowired TransferService transfers;
  @Autowired AtmWithdrawalService withdrawals;
  @Autowired Registry registry;

  @BeforeEach
  void setUp() {
    faults.clearAll();
    registry.register(
        new RegisterInstitution(
            ATM,
            "Fault count ATM",
            InstitutionType.ATM,
            ATM_URL,
            Set.of(Capability.CASH_DISPENSE, Capability.STATUS_QUERY)));
    registry.addMember("sandbox", ATM);
    when(participantClient.applyLeg(any(), any(), any()))
        .thenReturn(PaymentCallOutcome.completed("ack"));
    when(participantClient.dispenseCash(eq(ATM_URL), any(), any()))
        .thenAnswer(
            call -> {
              var request = call.getArgument(2, AtmDispenseRequestPayload.class);
              return AtmCallOutcome.completed(
                  dispensed(request.transactionId(), "200.00", "0.00", "DISPENSED"));
            });
  }

  @AfterEach
  void tearDown() {
    faults.clearAll();
  }

  @Test
  @DisplayName("A transfer that could not be saved gives its fault back, a saved one uses it up")
  void unsavedTransferGivesTheCountBack() {
    String fault = register("bank-b", FaultType.TIMEOUT, null, null);
    failTheNextSaveOf(TransferState.UNKNOWN);

    assertThatThrownBy(this::transfer).isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(remaining(fault)).isEqualTo(1);

    assertThat(transfer().getState()).isEqualTo(TransferState.UNKNOWN);
    assertThat(remaining(fault)).isZero();
    assertThat(transfer().getState()).isEqualTo(TransferState.COMPLETED);
  }

  @Test
  @DisplayName("A withdrawal gives back only the fault that no save followed")
  void unsavedDispenseGivesOnlyItsOwnCountBack() {
    String onDebit = register("bank-a", FaultType.DELAY, 0, "DEBIT");
    String onDispense = register(ATM, FaultType.TIMEOUT, null, null);
    failTheNextSaveOf(TransferState.UNKNOWN);

    assertThatThrownBy(this::withdraw).isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(remaining(onDebit)).isZero();
    assertThat(remaining(onDispense)).isEqualTo(1);

    assertThat(withdraw().getState()).isEqualTo(TransferState.UNKNOWN);
    assertThat(remaining(onDispense)).isZero();
    assertThat(withdraw().getState()).isEqualTo(TransferState.COMPLETED);
  }

  @Test
  @DisplayName("A resolve that could not be saved gives its fault back")
  void unsavedResolveGivesTheCountBack() {
    register("bank-b", FaultType.TIMEOUT, null, null);
    String id = transfer().getId();
    String fault = register("bank-b", FaultType.TIMEOUT, null, "RESOLVE_CREDIT");
    when(participantClient.queryLegStatus(any(), eq(id), eq("DEBIT")))
        .thenReturn(
            Optional.of(
                new LegResponsePayload(id, "DEBIT", "COMPLETED", null, "ack", "SYNTHETIC")));
    when(participantClient.queryLegStatus(any(), eq(id), eq("CREDIT")))
        .thenReturn(Optional.empty());
    failTheNextSaveOf(TransferState.UNKNOWN);

    assertThatThrownBy(() -> transfers.resolveTransfer(id))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(remaining(fault)).isEqualTo(1);

    assertThat(transfers.resolveTransfer(id).getState()).isEqualTo(TransferState.UNKNOWN);
    assertThat(remaining(fault)).isZero();
    assertThat(transfers.resolveTransfer(id).getState()).isEqualTo(TransferState.COMPLETED);
  }

  @Test
  @DisplayName("A confirmation that rolls back as a whole doesn't give its fault back twice")
  void rolledBackConfirmationKeepsTheCountAsItWas() {
    register(ATM, FaultType.TIMEOUT, null, null);
    String id = withdraw().getId();
    String fault = register("bank-a", FaultType.TIMEOUT, null, "COMPENSATE_UNFULFILLED");
    var partial = dispensed(id, "80.00", "120.00", "PARTIALLY_DISPENSED");
    failTheNextSaveOf(TransferState.UNKNOWN);

    assertThatThrownBy(() -> withdrawals.confirmDispense(id, partial))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(remaining(fault)).isEqualTo(1);

    withdrawals.confirmDispense(id, partial);
    assertThat(remaining(fault)).isZero();
  }

  private void failTheNextSaveOf(TransferState state) {
    doThrow(new DataAccessResourceFailureException("connection lost"))
        .doCallRealMethod()
        .when(persistence)
        .persistTransfer(argThat(t -> t != null && t.getState() == state));
  }

  private String register(String target, FaultType type, Integer delayMs, String stage) {
    return faults
        .register(
            new FaultRuleDto(
                null, target, type, delayMs, 1.0, 1, null, stage, FaultBehavior.BEFORE_PROCESSING))
        .faultId();
  }

  private int remaining(String faultId) {
    return faults.listActive().stream()
        .filter(rule -> rule.faultId().equals(faultId))
        .mapToInt(FaultRuleDto::times)
        .sum();
  }

  private Transfer transfer() {
    return transfers
        .executeTransfer(
            "sandbox",
            "fault-count-" + UUID.randomUUID(),
            new CreateTransferRequest(
                new AccountRefDto("bank-a", "ACC-1"),
                new AccountRefDto("bank-b", "ACC-2"),
                new MoneyDto("50.00", "USD"),
                "FAULT-COUNT"))
        .transfer();
  }

  private Transfer withdraw() {
    return withdrawals
        .executeWithdrawal(
            "sandbox",
            "fault-count-" + UUID.randomUUID(),
            new AtmWithdrawalRequest(
                new AccountRefDto("bank-a", "ACC-1"),
                ATM,
                new MoneyDto("200.00", "USD"),
                "FAULT-COUNT"))
        .transfer();
  }

  private static AtmDispenseResponsePayload dispensed(
      String transactionId, String amount, String unfulfilled, String status) {
    return new AtmDispenseResponsePayload(
        "DISPENSE_STATUS_CONFIRMED",
        ATM,
        transactionId,
        "USD",
        "200.00",
        amount,
        unfulfilled,
        status,
        null,
        "SYNTHETIC");
  }
}
