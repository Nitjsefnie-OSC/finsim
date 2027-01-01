package io.github.mhnuk2007.finsim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import io.github.mhnuk2007.finsim.core.PendingAction;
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
import io.github.mhnuk2007.finsim.transfer.TransferExceptions.TransferNotResolvableException;
import io.github.mhnuk2007.finsim.transfer.TransferService;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmCallOutcome;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.AtmDispenseResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegRequestPayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.LegResponsePayload;
import io.github.mhnuk2007.finsim.transfer.internal.ParticipantClient.PaymentCallOutcome;
import io.github.mhnuk2007.finsim.transfer.internal.TransferTraceRecorder;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Issue #585: a request that lost its transfer to another one moves no money and no cash. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ExecutionOwnershipTests {

  private static final String ATM = "atm-ownership";
  private static final Duration WAIT = Duration.ofSeconds(30);

  /** What a flow sends, posts and leaves on the payer's and the payee's account, in this order. */
  private record Effects(
      List<String> sent, List<String> posted, String payer, String payee, TransferState state) {}

  private static final Effects CREDITED =
      new Effects(
          List.of("debit", "credit"),
          List.of("credit", "debit"),
          "-200.00",
          "200.00",
          TransferState.COMPLETED);

  @MockitoBean ParticipantClient participantClient;
  @MockitoSpyBean TransferTraceRecorder recorder;
  @Autowired TransferService transfers;
  @Autowired AtmWithdrawalService withdrawals;
  @Autowired FaultService faults;
  @Autowired Registry registry;
  @Autowired JdbcTemplate jdbc;

  private final String key = "ownership-" + UUID.randomUUID();
  private final String account = "ACC-" + UUID.randomUUID();

  // The participants: what reached them, and what they answer when asked.
  private final List<String> sent = new CopyOnWriteArrayList<>();
  private final Map<String, String> legs = new ConcurrentHashMap<>();
  private final Map<String, AtmDispenseResponsePayload> dispensed = new ConcurrentHashMap<>();
  private final Set<String> rejected = ConcurrentHashMap.newKeySet();
  private volatile Consumer<String> whileSending = leg -> {};
  private volatile Runnable whileAskedForTheCredit = () -> {};
  private volatile Runnable whileAskedForTheDispense = () -> {};

  @BeforeEach
  void participantsKeepWhatTheyApplied() {
    faults.clearAll();
    registry.register(
        new RegisterInstitution(
            ATM,
            "Ownership ATM",
            InstitutionType.ATM,
            "http://localhost:9016",
            Set.of(Capability.CASH_DISPENSE, Capability.STATUS_QUERY)));
    registry.addMember("sandbox", ATM);

    when(participantClient.applyLeg(any(), any(), any()))
        .thenAnswer(
            call -> {
              LegRequestPayload leg = call.getArgument(2);
              String name = nameOf(call.getArgument(1));
              arrives(name);
              String status = rejected.contains(name) ? "REJECTED" : "COMPLETED";
              legs.put(leg.transactionId() + leg.direction(), status);
              return status.equals("REJECTED")
                  ? PaymentCallOutcome.rejected("AC04", "Account closed")
                  : PaymentCallOutcome.completed("ack");
            });
    when(participantClient.queryLegStatus(any(), any(), any()))
        .thenAnswer(
            call -> {
              String id = call.getArgument(1);
              String direction = call.getArgument(2);
              assertNoTransaction();
              if (direction.equals("CREDIT")) {
                whileAskedForTheCredit.run();
              }
              return Optional.ofNullable(legs.get(id + direction))
                  .map(
                      status ->
                          new LegResponsePayload(
                              id,
                              direction,
                              status,
                              status.equals("REJECTED") ? "AC04" : null,
                              "ack",
                              "SYNTHETIC"));
            });
    when(participantClient.dispenseCash(any(), any(), any()))
        .thenAnswer(
            call -> {
              arrives("dispense");
              var answer =
                  paidOut80(call.<AtmDispenseRequestPayload>getArgument(2).transactionId());
              dispensed.put(answer.transactionId(), answer);
              return AtmCallOutcome.completed(answer);
            });
    when(participantClient.queryAtmDispenseStatus(any(), any()))
        .thenAnswer(
            call -> {
              assertNoTransaction();
              whileAskedForTheDispense.run();
              return Optional.ofNullable(dispensed.get(call.<String>getArgument(1)));
            });
  }

  @AfterEach
  void tearDown() {
    faults.clearAll();
  }

  static Stream<Arguments> callsThatMoveMoneyOrCash() {
    Map<String, Effects> expected =
        Map.of(
            "DEBIT",
            new Effects(List.of(), List.of(), "0", "0", TransferState.REJECTED),
            "CREDIT",
            CREDITED,
            "REVERSAL",
            new Effects(
                List.of("debit", "credit", "rev"),
                List.of("debit", "reversal"),
                "0",
                "0",
                TransferState.REJECTED),
            "ATM_DISPENSE",
            new Effects(
                List.of("debit", "adjustment"),
                List.of("adjustment", "debit"),
                "0",
                "0",
                TransferState.REJECTED),
            "COMPENSATE_UNFULFILLED",
            new Effects(
                List.of("debit", "dispense", "adjustment"),
                List.of("adjustment", "debit", "dispense"),
                "-80.00",
                "80.00",
                TransferState.COMPLETED));
    return expected.entrySet().stream()
        .flatMap(
            call ->
                Stream.of(FaultType.DELAY, FaultType.TIMEOUT, FaultType.DUPLICATE_DELIVERY)
                    .map(fault -> Arguments.of(call.getKey(), fault, call.getValue())));
  }

  @ParameterizedTest(name = "{0} with {1}")
  @MethodSource("callsThatMoveMoneyOrCash")
  @DisplayName("A request overtaken before a call doesn't send it")
  void overtakenBeforeTheCall(String stage, FaultType fault, Effects expected) {
    boolean atm = stage.equals("ATM_DISPENSE") || stage.equals("COMPENSATE_UNFULFILLED");
    if (stage.equals("REVERSAL")) {
      rejected.add("credit");
    }
    register(stage, fault);
    onTheFault(this::resolveOnceStale);

    assertThatThrownBy(atm ? this::withdraw : this::transfer)
        .isInstanceOf(OptimisticLockingFailureException.class);

    assertSettled(expected, atm);
  }

  @Test
  @DisplayName("A request overtaken before the withdrawal is debited doesn't send the debit")
  void overtakenBeforeTheDebitOfAWithdrawal() {
    register("DEBIT", FaultType.DELAY);
    onTheFault(this::resolveOnceStale);

    assertThatThrownBy(this::withdraw).isInstanceOf(OptimisticLockingFailureException.class);

    assertSettled(new Effects(List.of(), List.of(), "0", "0", TransferState.REJECTED), true);
  }

  @Test
  @DisplayName("A payment overtaken while its credit is under way posts nothing")
  void overtakenDuringTheCredit() {
    whileSending =
        leg -> {
          if (leg.equals("credit")) {
            whileSending = other -> {};
            legs.put(id() + "CREDIT", "COMPLETED");
            resolveOnceStale();
          }
        };

    assertThatThrownBy(this::transfer).isInstanceOf(OptimisticLockingFailureException.class);

    assertSettled(CREDITED, false);
  }

  @Test
  @DisplayName("A withdrawal overtaken between two deliveries of its dispense sends no second one")
  void overtakenBetweenTwoDeliveries() {
    register("ATM_DISPENSE", FaultType.DUPLICATE_DELIVERY);
    whileSending =
        leg -> {
          if (leg.equals("dispense")) {
            whileSending = other -> {};
            dispensed.put(id(), paidOut80(id()));
            resolveOnceStale();
          }
        };

    assertThatThrownBy(this::withdraw).isInstanceOf(OptimisticLockingFailureException.class);

    assertSettled(
        new Effects(
            List.of("debit", "dispense", "adjustment"),
            List.of("adjustment", "debit", "dispense"),
            "-80.00",
            "80.00",
            TransferState.COMPLETED),
        true);
  }

  @Test
  @DisplayName("A delay makes the transfer stale, but it can't be claimed once its call is sent")
  void callUnderWayIsNotClaimable() {
    register("CREDIT", FaultType.DELAY);
    onTheFault(this::makeStale);
    AtomicReference<Throwable> claim = new AtomicReference<>();
    whileSending =
        leg -> {
          if (leg.equals("credit")) {
            whileSending = other -> {};
            claim.set(
                elsewhere(() -> transfers.resolveTransfer(id()))
                    .handle((transfer, failure) -> failure)
                    .join());
          }
        };

    assertThat(transfer().getState()).isEqualTo(TransferState.COMPLETED);

    assertThat(claim.get())
        .rootCause()
        .isInstanceOf(TransferNotResolvableException.class)
        .hasMessageContaining("still IN_PROGRESS");
    assertEffects(
        new Effects(
            List.of("debit", "credit"),
            List.of("settle"),
            "-200.00",
            "200.00",
            TransferState.COMPLETED),
        false);
  }

  @Test
  @DisplayName("Two resolutions of a payment at once send and post one credit")
  void paymentResolvedTwiceAtOnce() {
    register("CREDIT", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat(transfer().getState()).isEqualTo(TransferState.UNKNOWN);
    CyclicBarrier bothAsked = new CyclicBarrier(2);
    whileAskedForTheCredit = () -> awaitOther(bothAsked);

    resolveTwiceAtOnce();

    assertSettled(CREDITED, false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  @DisplayName("Two resolutions of a withdrawal at once send and post one compensation")
  void withdrawalResolvedTwiceAtOnce(boolean paidOut) {
    register("ATM_DISPENSE", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat(withdraw().getState()).isEqualTo(TransferState.UNKNOWN);
    if (paidOut) {
      dispensed.put(id(), paidOut80(id()));
    }
    CyclicBarrier bothAsked = new CyclicBarrier(2);
    whileAskedForTheDispense = () -> awaitOther(bothAsked);

    resolveTwiceAtOnce();

    assertSettled(
        paidOut
            ? new Effects(
                List.of("debit", "adjustment"),
                List.of("adjustment", "debit", "dispense"),
                "-80.00",
                "80.00",
                TransferState.COMPLETED)
            : new Effects(
                List.of("debit", "adjustment"),
                List.of("adjustment", "debit"),
                "0",
                "0",
                TransferState.REJECTED),
        true);
  }

  @Test
  @DisplayName("A confirmation saves the outcome, then sends the compensation outside of it")
  void confirmationSendsTheCompensationOutsideATransaction() {
    register("ATM_DISPENSE", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat(withdraw().getState()).isEqualTo(TransferState.UNKNOWN);
    AtomicReference<String> pending = new AtomicReference<>();
    whileSending = leg -> pending.set(elsewhere(this::pendingAction).join());

    withdrawals.confirmDispense(id(), paidOut80(id()));

    assertThat(pending).hasValue("COMPENSATE_UNFULFILLED");
    Effects settled =
        new Effects(
            List.of("debit", "adjustment"),
            List.of("adjustment", "debit", "dispense"),
            "-80.00",
            "80.00",
            TransferState.COMPLETED);
    assertEffects(settled, true);
    withdrawals.confirmDispense(id(), paidOut80(id()));
    assertEffects(settled, true);
  }

  @Test
  @DisplayName("A credit that /resolve sends and the bank rejects is saved before the reversal")
  void rejectedCreditIsSavedBeforeItsReversal() {
    register("CREDIT", FaultType.TIMEOUT, FaultBehavior.BEFORE_PROCESSING);
    assertThat(transfer().getState()).isEqualTo(TransferState.UNKNOWN);
    rejected.add("credit");
    AtomicReference<String> pending = new AtomicReference<>();
    whileSending =
        leg -> {
          if (leg.equals("rev")) {
            pending.set(elsewhere(this::pendingAction).join());
          }
        };

    assertThat(transfers.resolveTransfer(id()).getReasonCode()).isEqualTo("AC04");

    assertThat(pending).hasValue("REVERSE_DEBIT");
    assertEffects(
        new Effects(
            List.of("debit", "credit", "rev"),
            List.of("debit", "reversal"),
            "0",
            "0",
            TransferState.REJECTED),
        false);
  }

  @Test
  @DisplayName("A compensation that the bank rejects at once leaves the withdrawal to a person")
  void rejectedCompensationNeedsReview() {
    rejected.add("adjustment");

    Transfer withdrawal = withdraw();

    assertThat(withdrawal.getState()).isEqualTo(TransferState.UNKNOWN);
    assertThat(withdrawal.getPendingAction()).isEqualTo(PendingAction.COMPENSATE_UNFULFILLED);
    assertThat(withdrawal.isNeedsManualReview()).isTrue();
    assertThat(withdrawals.getWithdrawal(id()).reasonCode()).isEqualTo("AC04");
  }

  private void arrives(String name) {
    assertNoTransaction();
    sent.add(name);
    whileSending.accept(name);
  }

  private static void assertNoTransaction() {
    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
  }

  /** {@code debit}, {@code credit}, {@code rev} or {@code adjustment}. */
  private static String nameOf(String idempotencyKey) {
    return idempotencyKey.startsWith("finsim:adjustment:")
        ? "adjustment"
        : idempotencyKey.substring(idempotencyKey.lastIndexOf('-') + 1);
  }

  private void register(String stage, FaultType type) {
    register(
        stage,
        type,
        type == FaultType.TIMEOUT
            ? FaultBehavior.RESPONSE_LOST_AFTER_PROCESSING
            : FaultBehavior.BEFORE_PROCESSING);
  }

  private void register(String stage, FaultType type, FaultBehavior behavior) {
    String target =
        switch (stage) {
          case "CREDIT" -> "bank-b";
          case "ATM_DISPENSE" -> ATM;
          default -> "bank-a";
        };
    Integer delayMs = type == FaultType.DELAY ? 1 : null;
    faults.register(new FaultRuleDto(null, target, type, delayMs, 1.0, 1, null, stage, behavior));
  }

  /** FinSim records a fault before the delay or the call that it changes. */
  private void onTheFault(Runnable meanwhile) {
    doAnswer(
            recorded -> {
              Object result = recorded.callRealMethod();
              assertThat(CompletableFuture.runAsync(meanwhile)).succeedsWithin(WAIT);
              return result;
            })
        .when(recorder)
        .recordFaultInjected(anyString(), anyString(), anyString(), anyString(), any());
  }

  private static <T> CompletableFuture<T> elsewhere(Supplier<T> work) {
    return CompletableFuture.supplyAsync(work).orTimeout(WAIT.toSeconds(), TimeUnit.SECONDS);
  }

  private void makeStale() {
    jdbc.update(
        "update transfers set updated_at = updated_at - interval '1 hour' where id = ?", id());
  }

  private void resolveOnceStale() {
    makeStale();
    assertThat(elsewhere(() -> transfers.resolveTransfer(id())))
        .succeedsWithin(WAIT)
        .satisfies(transfer -> assertThat(transfer.getState().isTerminal()).isTrue());
  }

  private void resolveTwiceAtOnce() {
    var first = elsewhere(() -> transfers.resolveTransfer(id()));
    var second = elsewhere(() -> transfers.resolveTransfer(id()));
    assertThat(CompletableFuture.allOf(first, second)).succeedsWithin(WAIT);
  }

  private static void awaitOther(CyclicBarrier barrier) {
    try {
      barrier.await(WAIT.toSeconds(), TimeUnit.SECONDS);
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  private void assertEffects(Effects expected, boolean atm) {
    String payee = atm ? "TERMINAL" : account;
    assertThat(sent).isEqualTo(expected.sent());
    assertThat(
            jdbc.queryForList(
                "select split_part(idempotency_key, ':', 2) from journal_entries"
                    + " where transaction_id = ? order by 1",
                String.class,
                id()))
        .isEqualTo(expected.posted());
    assertThat(moved("bank-a", account)).isEqualByComparingTo(expected.payer());
    assertThat(moved(atm ? ATM : "bank-b", payee)).isEqualByComparingTo(expected.payee());
    assertThat(transfers.getTransfer(id()).getState()).isEqualTo(expected.state());
  }

  private BigDecimal moved(String institution, String reference) {
    return jdbc.queryForObject(
        """
        select coalesce(sum(case p.direction when 'CREDIT' then p.amount else -p.amount end), 0)
          from journal_postings p
          join journal_entries e on e.id = p.journal_entry_id
          join accounts a on a.id = p.account_id
         where e.transaction_id = ? and a.institution_id = ? and a.account_reference = ?
        """,
        BigDecimal.class,
        id(),
        institution,
        reference);
  }

  /** The expected effects, also after another {@code /resolve} and the same request again. */
  private void assertSettled(Effects expected, boolean atm) {
    assertEffects(expected, atm);
    assertThat(transfers.resolveTransfer(id()).getState()).isEqualTo(expected.state());
    assertThat((atm ? withdraw() : transfer()).getState()).isEqualTo(expected.state());
    assertEffects(expected, atm);
  }

  private String id() {
    return jdbc.queryForObject(
        "select id from transfers where idempotency_key = ?", String.class, key);
  }

  private String pendingAction() {
    return jdbc.queryForObject(
        "select pending_action from transfers where id = ?", String.class, id());
  }

  private Transfer transfer() {
    return transfers
        .executeTransfer(
            "sandbox",
            key,
            new CreateTransferRequest(
                new AccountRefDto("bank-a", account),
                new AccountRefDto("bank-b", account),
                new MoneyDto("200.00", "USD"),
                "OWNERSHIP"))
        .transfer();
  }

  private Transfer withdraw() {
    return withdrawals
        .executeWithdrawal(
            "sandbox",
            key,
            new AtmWithdrawalRequest(
                new AccountRefDto("bank-a", account),
                ATM,
                new MoneyDto("200.00", "USD"),
                "OWNERSHIP"))
        .transfer();
  }

  private static AtmDispenseResponsePayload paidOut80(String id) {
    return new AtmDispenseResponsePayload(
        "DISPENSE_STATUS_CONFIRMED",
        ATM,
        id,
        "USD",
        "200.00",
        "80.00",
        "120.00",
        "PARTIALLY_DISPENSED",
        "ATM_HARDWARE_FAULT",
        "SYNTHETIC");
  }
}
