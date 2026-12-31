# Restore drill

This page records the last time a backup of the production stack was restored on another host ([#380](https://github.com/mhnuk2007/finsim/issues/380)). The steps are in the [deployment guide](deployment-oracle-cloud.md#backing-up-postgresql-and-restoring-on-another-host).

## 2026-12-31

| | Result |
|---|---|
| Old host and new host | Two GitHub-hosted runners (Ubuntu 26.04, x86-64, 4 processors, 16 GB), each with a fresh disk. Only the backup directory went from one to the other |
| Data | Synthetic: two runs, 47 transfers, 47 journal entries. Payments went on while the backup was made |
| Age of the backup when the restore began | 29 s |
| Database restored and compared | 13 s |
| All services healthy | 184 s, with every image built from source |
| Reconciliation | Every table has the rows and the content of the backup, the journal totals of both runs match, and every journal entry balances |
| Transfers and traces of both runs | The API answers as before, byte for byte |
| Snapshot of the old host | Refused with `422 SNAPSHOT_INCOMPATIBLE` |

The restore refused a backup with one changed byte, and a database that had tables already.

These times are no measurement of your deployment. An Ampere or Micro instance builds more slowly, a larger database takes longer to restore, and the age of the backup depends on how often you make one. Time to provision the host, install Docker and move the domain comes on top.

## What did not come back

The API began a new run. Beside the state listed in the [deployment guide](deployment-oracle-cloud.md#state-after-a-restore), the drill tried these:

- **A transfer that was `UNKNOWN`.** Its debit had been applied by the old `bank-a`. After the restore, Resolve asked the new `bank-a`, which had never seen it, so the transfer ended `REJECTED` ("Debit leg was not found at source institution"). For the old banks that is wrong.
- **An authorization with USD 60 left on hold.** Reading, capturing and voiding it answer `404`. Its rows are still in the database.
- **The key of a completed payment.** Sent again, it made a second payment in the new run.
- **Fault rules.** The list was empty, although the backup had one.

## Repeat it

Use two disposable hosts and synthetic data, never the production host.

1. Start the stack on the first host with `FINSIM_SIMULATION_CONTROL_ENABLED=true` and `FINSIM_PLATFORM_FAULT_INJECTION_ENABLED=true`. Send a payment, reset the simulation, send another one, and take a snapshot. Then lose a reply with a `TIMEOUT` rule, so that one transfer is `UNKNOWN`. A snapshot is refused while there is one.
2. Save the answers of `GET /api/v1/transfers/{transactionId}` and `/trace` for these payments. Run `scripts/restore-drill.sh backup` while more payments go on.
3. Copy the directory to the second host and run `scripts/restore-drill.sh restore` there.
4. Compare the same answers, restore the snapshot (expect `422`), and try the points above.
5. Replace the record on this page: date, hosts, times, age of the backup and what differed.
