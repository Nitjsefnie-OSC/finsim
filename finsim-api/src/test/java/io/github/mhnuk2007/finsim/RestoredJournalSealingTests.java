package io.github.mhnuk2007.finsim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Restores a dump into a fresh PostgreSQL cluster, whose transaction numbers start again below
 * those that sealed the journal entries in the dump (Issue #563).
 */
@Testcontainers
class RestoredJournalSealingTests {

  @Container static final PostgreSQLContainer<?> oldHost = cluster();
  @Container static final PostgreSQLContainer<?> newHost = cluster();

  /** Without autovacuum, so that only this test takes transaction numbers. */
  private static PostgreSQLContainer<?> cluster() {
    return new PostgreSQLContainer<>("postgres:17-alpine")
        .withDatabaseName("finsim")
        .withUsername("finsim")
        .withPassword("finsim")
        .withCommand("postgres", "-c", "fsync=off", "-c", "autovacuum=off");
  }

  @Test
  @DisplayName("Issue #563: a restored entry stays sealed when its transaction number comes again")
  void restoredEntryStaysSealed(@TempDir Path directory) throws Exception {
    Flyway.configure()
        .dataSource(oldHost.getJdbcUrl(), oldHost.getUsername(), oldHost.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    long sealedBy;
    try (Connection conn = connect(oldHost);
        Statement st = conn.createStatement()) {
      st.execute(
          """
          INSERT INTO accounts
            (id, simulation_run_id, institution_id, account_reference, currency, provenance)
          VALUES
            ('acc-a', 'run-1', 'bank-a', 'ACC-1', 'USD', 'SYNTHETIC'),
            ('acc-b', 'run-1', 'bank-b', 'ACC-2', 'USD', 'SYNTHETIC')
          """);
      useTransactionNumbersUpTo(st, currentTransaction(st) + 3000);
      conn.setAutoCommit(false);
      insertEntry(st, "je-old");
      insertPostings(st, "je-old", 1);
      conn.commit();
      sealedBy = number(st, "SELECT created_xid::text::bigint FROM journal_entries");
    }

    run(oldHost, "pg_dump", "-Fc", "-U", "finsim", "-f", "/tmp/finsim.dump", "finsim");
    Path dump = directory.resolve("finsim.dump");
    oldHost.copyFileFromContainer("/tmp/finsim.dump", dump.toString());
    newHost.copyFileToContainer(MountableFile.forHostPath(dump), "/tmp/finsim.dump");
    run(
        newHost,
        "pg_restore",
        "--exit-on-error",
        "--single-transaction",
        "--no-owner",
        "-U",
        "finsim",
        "-d",
        "finsim",
        "/tmp/finsim.dump");

    try (Connection conn = connect(newHost);
        Statement st = conn.createStatement()) {
      assertThat(currentTransaction(st)).isLessThan(sealedBy - 1);
      useTransactionNumbersUpTo(st, sealedBy - 1);
      conn.setAutoCommit(false);
      assertThat(currentTransaction(st)).isEqualTo(sealedBy);
      assertThatThrownBy(() -> insertPostings(st, "je-old", 3))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("Cannot append posting to finalized journal entry je-old");
      conn.rollback();

      insertEntry(st, "je-new");
      insertPostings(st, "je-new", 1);
      conn.setSavepoint();
      insertEntry(st, "je-savepoint");
      insertPostings(st, "je-savepoint", 1);
      conn.commit();
      assertThat(number(st, "SELECT count(*) FROM journal_postings")).isEqualTo(6);
    }
  }

  private static Connection connect(PostgreSQLContainer<?> host) throws SQLException {
    return DriverManager.getConnection(host.getJdbcUrl(), host.getUsername(), host.getPassword());
  }

  private static void run(PostgreSQLContainer<?> host, String... command) throws Exception {
    var result = host.execInContainer(command);
    assertThat(result.getExitCode()).as(result.getStderr()).isZero();
  }

  private static long number(Statement st, String sql) throws SQLException {
    try (ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static long currentTransaction(Statement st) throws SQLException {
    return number(st, "SELECT pg_current_xact_id()::text::bigint");
  }

  private static void useTransactionNumbersUpTo(Statement st, long last) throws SQLException {
    st.execute(
        """
        DO $$ BEGIN
          WHILE pg_current_xact_id()::text::bigint < %d LOOP COMMIT; END LOOP;
        END $$
        """
            .formatted(last));
  }

  private static void insertEntry(Statement st, String id) throws SQLException {
    st.execute(
        """
        INSERT INTO journal_entries
          (id, simulation_run_id, transaction_id, idempotency_key, entry_type, virtual_timestamp,
           description, provenance)
        VALUES ('%1$s', 'run-1', 'tx-%1$s', 'key-%1$s', 'STANDARD', now(), 'test', 'SYNTHETIC')
        """
            .formatted(id));
  }

  private static void insertPostings(Statement st, String entryId, int sequence)
      throws SQLException {
    st.execute(
        """
        INSERT INTO journal_postings
          (id, simulation_run_id, journal_entry_id, account_id, direction, amount, currency,
           sequence_num, provenance)
        VALUES
          ('%1$s-%2$d', 'run-1', '%1$s', 'acc-a', 'DEBIT', 5, 'USD', %2$d, 'SYNTHETIC'),
          ('%1$s-%3$d', 'run-1', '%1$s', 'acc-b', 'CREDIT', 5, 'USD', %3$d, 'SYNTHETIC')
        """
            .formatted(entryId, sequence, sequence + 1));
  }
}
