package io.github.mhnuk2007.finsim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;

import io.github.mhnuk2007.finsim.simulation.SimulationDtos.SimulationSnapshotSummary;
import io.github.mhnuk2007.finsim.simulation.SimulationDtos.SnapshotRetention;
import io.github.mhnuk2007.finsim.simulation.SimulationExceptions.SnapshotRetiredException;
import io.github.mhnuk2007.finsim.simulation.SimulationLifecycleService;
import io.github.mhnuk2007.finsim.simulation.internal.SimulationAdvisoryLock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Issue #328: a snapshot is retired between the commit of its row and the end of its capture. */
@SpringBootTest(properties = "finsim.simulation.max-snapshots=1")
@Import(TestcontainersConfiguration.class)
class SnapshotPublicationRaceIntegrationTests {

  @Autowired SimulationLifecycleService lifecycle;
  @Autowired JdbcTemplate jdbc;
  @MockitoSpyBean SimulationAdvisoryLock advisoryLock;

  @Test
  @DisplayName("Issue #328: a snapshot retired before its capture ends leaves no image behind")
  void aRetirementDuringTheCaptureLeavesNoImageBehind() throws Exception {
    CountDownLatch committed = new CountDownLatch(1);
    CountDownLatch resume = new CountDownLatch(1);
    doAnswer(
            call -> {
              Object result = call.callRealMethod();
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                      committed.countDown();
                      await(resume);
                    }
                  });
              return result;
            })
        .when(advisoryLock)
        .acquireInTransaction();

    FutureTask<SimulationSnapshotSummary> capture =
        new FutureTask<>(() -> lifecycle.captureSnapshot("first", null));
    FutureTask<List<SimulationSnapshotSummary>> listing =
        new FutureTask<>(lifecycle::listSnapshots);
    String id;
    try {
      new Thread(capture).start();
      await(committed);
      id =
          jdbc.queryForObject(
              "SELECT snapshot_id FROM simulation_snapshots WHERE name = 'first'", String.class);
      runUntilDoneOrWaiting(listing);
      FutureTask<Void> retirement = new FutureTask<>(() -> lifecycle.retireSnapshot(id), null);
      runUntilDoneOrWaiting(retirement);

      resume.countDown();
      assertThat(capture.get(30, TimeUnit.SECONDS).snapshotId()).isEqualTo(id);
      retirement.get(30, TimeUnit.SECONDS);
    } finally {
      resume.countDown();
      doCallRealMethod().when(advisoryLock).acquireInTransaction();
    }

    // Before or after the retirement, but never a row of this boot without its image.
    assertThat(listing.get(30, TimeUnit.SECONDS)).allMatch(SimulationSnapshotSummary::restorable);
    assertThat(lifecycle.status().snapshots()).isEqualTo(new SnapshotRetention(0, 1, null));
    assertThat(lifecycle.listSnapshots()).isEmpty();
    assertThatThrownBy(() -> lifecycle.restoreSnapshot(id))
        .isInstanceOf(SnapshotRetiredException.class);
    assertThat(lifecycle.captureSnapshot("second", null).restorable()).isTrue();
  }

  /** Starts the task and returns once it has ended, or waits for something without a time limit. */
  private static void runUntilDoneOrWaiting(FutureTask<?> task) throws InterruptedException {
    Thread thread = new Thread(task);
    thread.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (!task.isDone() && thread.getState() != Thread.State.WAITING) {
      assertThat(System.nanoTime()).as("it ends or waits").isLessThan(deadline);
      Thread.sleep(5);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException ex) {
      throw new IllegalStateException(ex);
    }
  }
}
