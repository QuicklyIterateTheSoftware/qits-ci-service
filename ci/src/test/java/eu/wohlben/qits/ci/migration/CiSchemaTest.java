package eu.wohlben.qits.ci.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiStepStatus;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * <b>What the schema looks like once the lineage has run, against the engine it ships on.</b> The
 * migration is applied to a real PostgreSQL (see {@code testdb/EmbeddedPg}), so what is asserted
 * here is the shipped {@code V1__init.sql} rather than a description of it.
 *
 * <p>It exists because the check constraints are a set of DECISIONS, each argued in that file's
 * header, and postgres would permit every one of them. Two of those decisions used to be
 * self-enforcing: the H2 lineage removed the enum checks in V5 and in a java V9 that read
 * INFORMATION_SCHEMA, because H2 2.4.240 tied a compiled IN-set to the session that made it and
 * failed valid writes with 23514 — on a freshly bootstrapped platform that killed every run,
 * step-less. That defect is gone with H2 and with the migrations that answered it, and what remains
 * is a choice nothing in the code would notice being reversed. So it is pinned.
 *
 * <p>Read out of {@code pg_constraint} and not {@code information_schema.table_constraints}: postgres
 * lists a NOT NULL as a CHECK row there, so "no check constraints" would be unassertable through the
 * standard view. {@code contype = 'c'} is the real question.
 */
@QuarkusTest
public class CiSchemaTest {

  @Inject
  @DataSource("ci")
  AgroalDataSource ci;

  @Test
  public void noCheckConstraintGuardsAnEnumColumn() throws SQLException {
    // ci_run.status, ci_run.trigger_type and ci_step.status are catalogues that have grown once
    // already — V4 added QUEUED, and EVENT joined POST_RECEIVE — so the invariant lives where the
    // writes are: CiRunStatus, CiTriggerType and CiStepStatus are @Enumerated(STRING) and no code
    // path writes a status any other way. A database that also enumerated them would be a second
    // list to keep in step.
    assertEquals(List.of(), constraints("ci_run", 'c'));
    assertEquals(List.of(), constraints("ci_step", 'c'));
  }

  @Test
  public void theDaemonPinLadderIsGoneFromTheSchemaEntirely() throws SQLException {
    // This used to be theVerdictCheckIsTheOneThatStays, asserting ck_ci_daemon_pin_verdict — the one
    // check constraint V1 kept, on the grounds that a verdict is a closed statement about one
    // probe's outcome rather than a growing catalogue, and named so a widening would cost one line.
    // That was right and is now moot: there are no probes, so V18 drops the table and the check and
    // the unique index with it.
    //
    // Asserted as the table's ABSENCE rather than by deleting the case. A drop is the exception in
    // this lineage — every migration since V1 has added a nullable column and kept what was there —
    // and a migration that silently failed to apply is exactly the kind of thing that shows up
    // months later as an ORM mapping error nobody can place. This is one query and it says so now.
    assertFalse(tableExists("ci_daemon_pin"), "V18 drops ci_daemon_pin");
  }

  @Test
  public void theGatingColumnIsGoneFromCiRun() throws SQLException {
    // V19, and asserted as an absence for the reason above: a drop is the exception here, and a
    // migration that silently failed to apply surfaces months later as a mapping error nobody can
    // place. The column held a CLASSIFICATION of a verdict — the file's `gating:` flag ANDed with
    // the failing step's — and the concept is ruled out (ticket 9441bc6e). What really happened to
    // each run is untouched: `status` says whether it was green and `ci_step` says which step ended
    // it. Note V7 is NOT edited to say any of this; a comment there is a different V7 to every
    // database that has already run it, which has cost two releases on this lineage.
    assertNull(columnType("ci_run", "gating"), "V19 drops ci_run.gating");
  }

  private boolean tableExists(String table) throws SQLException {
    try (Connection connection = ci.getConnection();
        PreparedStatement statement =
            connection.prepareStatement("select to_regclass(?) is not null")) {
      statement.setString(1, table);
      try (ResultSet rows = statement.executeQuery()) {
        rows.next();
        return rows.getBoolean(1);
      }
    }
  }

  @Test
  public void everyConstraintThatCarriesARealGuaranteeIsThere() throws SQLException {
    // The dedupe constraint is the trigger engine's at-most-one-run-per-(event, trigger file)
    // guarantee and the FK is ci's own referential integrity. A translation that had swept the
    // schema clean of constraints would have taken both.
    assertEquals(1, constraints("ci_run", 'p').size());
    assertEquals(1, constraints("ci_step", 'p').size());
    assertTrue(constraints("ci_run", 'u').contains("uq_ci_run_event_trigger"));
    assertTrue(constraints("ci_step", 'f').contains("fk_ci_step_run"));
  }

  @Test
  public void everyStatusTheEnumsCanWriteInserts() throws SQLException {
    // The invariant the absent checks would have duplicated lives only in the enums now. This writes
    // the whole of all three domains and rolls back, so the schema is proven to accept what the
    // enums produce rather than assumed to.
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement run =
          connection.prepareStatement(
              "insert into ci_run (id, repo_id, branch, commit_sha, status, created_at,"
                  + " trigger_type, config_path) values (?, 'schema-probe', 'main', '0', ?,"
                  + " current_timestamp, ?, '.config/qits/ci-post-receive.yml')")) {
        int i = 0;
        for (CiRunStatus status : CiRunStatus.values()) {
          for (CiTriggerType trigger : CiTriggerType.values()) {
            run.setString(1, "schema-probe-" + i++);
            run.setString(2, status.name());
            run.setString(3, trigger.name());
            run.executeUpdate();
          }
        }
      }
      try (PreparedStatement step =
          connection.prepareStatement(
              "insert into ci_step (id, run_id, step_index, image, status)"
                  + " values (?, 'schema-probe-0', 0, 'alpine:3', ?)")) {
        int i = 0;
        for (CiStepStatus status : CiStepStatus.values()) {
          step.setString(1, "schema-probe-step-" + i++);
          step.setString(2, status.name());
          step.executeUpdate();
        }
      }
      connection.rollback();
    }
  }

  @Test
  public void theUnboundedColumnsAreTextAndNotLargeObjects() throws SQLException {
    // The one entity mapping the move had to change. On postgres @Lob means a LARGE OBJECT —
    // Hibernate binds an oid — and a column that came out `oid` here would fail every step write at
    // runtime while this suite stayed green about everything else.
    assertEquals("text", columnType("ci_step", "output"));
    assertEquals("text", columnType("ci_run", "trigger_event_payload"));
    assertEquals("text", columnType("ci_run", "trigger_config"));
    // V15's half of the same rule: the closure is a canonical JSON array whose length is the
    // platform's dependency graph, so it is text for trigger_event_payload's reason exactly.
    assertEquals("text", columnType("ci_run", "downstream_repos"));
    // V16's half of it: the prediction is a JSON array whose length is the pipeline's, which is
    // likewise not a number this schema should pick.
    assertEquals("text", columnType("ci_run", "expected_step_durations"));
    // V21's half of it: the pins are a JSON object whose size is the pipeline's distinct image
    // count, read whole and queried into by nothing — downstream_repos' decision a third time.
    assertEquals("text", columnType("ci_run", "step_images"));
  }

  @Test
  public void aRunIsALeaseAndTheRunnerTableIsGone() throws SQLException {
    // V39 (epic qits-1481): a run holds a lease on an execution target, and qits-ci holds no runner
    // of its own any more. Both new columns are uuids with NO foreign key — the lease and the target
    // are qits-system's rows — and every runner column is gone with its table.
    assertFalse(tableExists("ci_runner"), "V39 drops ci_runner");
    assertEquals("uuid", columnType("ci_run", "lease_id"));
    assertEquals("uuid", columnType("ci_run", "target_id"));
    assertNull(columnType("ci_run", "runner_id"));
    assertNull(columnType("ci_run", "target_runner_id"));
    assertNull(columnType("ci_run", "avoid_runner_ids"));
    assertEquals(List.of(), constraints("ci_run", 'f'));
    // The purpose stays, and keeps its default: historical health checks carry the other value.
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement run =
          connection.prepareStatement(
              "insert into ci_run (id, repo_id, branch, commit_sha, status, created_at,"
                  + " trigger_type, config_path) values ('lease-probe', 'schema-probe', 'main',"
                  + " '0', 'QUEUED', current_timestamp, 'EVENT', '.config/qits/release.yml')"
                  + " returning purpose, lease_id, target_id")) {
        try (ResultSet defaults = run.executeQuery()) {
          assertTrue(defaults.next());
          assertEquals("BUILD", defaults.getString(1));
          assertNull(defaults.getObject(2));
          assertNull(defaults.getObject(3));
        }
      }
      connection.rollback();
    }
  }

  @Test
  public void theStepImagePinColumnIsNullableAndTakesBothArms() throws SQLException {
    // V21. A run pins its step images at accept, and NOTHING PINNED is an ordinary run rather than
    // a gap: a pipeline whose every step names an image this platform does not publish (alpine:3,
    // docker:28-dind) has nothing to resolve, and every row older than the column genuinely does
    // not know. Written and rolled back rather than described, so the lineage is proven to accept a
    // run that recorded its toolchain and a run that recorded none.
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement run =
          connection.prepareStatement(
              "insert into ci_run (id, repo_id, branch, commit_sha, status, created_at,"
                  + " trigger_type, config_path, step_images) values (?,"
                  + " 'schema-probe', 'main', '0', 'QUEUED', current_timestamp, 'EVENT',"
                  + " '.config/qits/release.yml', ?)")) {
        run.setString(1, "image-probe-pinned");
        run.setString(
            2,
            "{\"r:8080/qits/build-images/ci-base:latest\":\"r:8080/qits/build-images/ci-base@sha256:"
                + "a".repeat(64)
                + "\"}");
        run.executeUpdate();
        run.setString(1, "image-probe-unpinned");
        run.setString(2, null);
        run.executeUpdate();
      }
      connection.rollback();
    }
  }

  @Test
  public void theExpectedStepDurationColumnIsNullableAndTakesBothArms() throws SQLException {
    // V16. A prediction exists only when every planned step has history to predict from, so the
    // ordinary value is NONE: a repository's first run, the first run after a pipeline grew a step
    // or changed a step's image, and every row recorded before the migration all carry null — which
    // is why there is no backfill and no not-null. Written and rolled back rather than described, so
    // the lineage is proven to accept a run that predicts and a run that does not.
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement run =
          connection.prepareStatement(
              "insert into ci_run (id, repo_id, branch, commit_sha, status, created_at,"
                  + " trigger_type, config_path, expected_step_durations) values (?,"
                  + " 'schema-probe', 'main', '0', 'QUEUED', current_timestamp, 'EVENT',"
                  + " '.config/qits/ci-event-release-request.yml', ?)")) {
        run.setString(1, "duration-probe-predicted");
        run.setString(2, "[10000,90000]");
        run.executeUpdate();
        run.setString(1, "duration-probe-silent");
        run.setString(2, null);
        run.executeUpdate();
      }
      connection.rollback();
    }
  }

  @Test
  public void theOrderingInputColumnsAreNullableAndTakeBothArms() throws SQLException {
    // V15. Both are ordering inputs and both are OPTIONAL by design: only two of the events on this
    // bus carry a priority, only one carries a closure, and every row recorded before the campaign
    // has neither — so a not-null column would have needed a value nobody published. Written and
    // rolled back rather than described, so the lineage is proven to accept a run that states both
    // and a run that states neither.
    assertEquals("character varying", columnType("ci_run", "priority"));
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement run =
          connection.prepareStatement(
              "insert into ci_run (id, repo_id, branch, commit_sha, status, created_at,"
                  + " trigger_type, config_path, priority, downstream_repos) values (?,"
                  + " 'schema-probe', 'main', '0', 'QUEUED', current_timestamp, 'EVENT',"
                  + " '.config/qits/ci-event-release-request.yml', ?, ?)")) {
        run.setString(1, "ordering-probe-stated");
        run.setString(2, "BLOCKING");
        run.setString(3, "[\"qits-ci-frontend\",\"qits-ci-service\"]");
        run.executeUpdate();
        run.setString(1, "ordering-probe-silent");
        run.setString(2, null);
        run.setString(3, null);
        run.executeUpdate();
      }
      connection.rollback();
    }
  }

  @Test
  public void theRepositoryIdentityColumnsAreNullableAndTakeBothArms() throws SQLException {
    // V5. Both halves of the public coordinate are optional BY DESIGN: an id-addressed push
    // announces neither, and no historical row has them, so a not-null column would have needed a
    // value nobody pushed. Written and rolled back rather than described, so the lineage is proven
    // to accept a run with names and one without.
    assertEquals("character varying", columnType("ci_run", "project_id"));
    assertEquals("character varying", columnType("ci_run", "repo_name"));
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement run =
          connection.prepareStatement(
              "insert into ci_run (id, repo_id, project_id, repo_name, branch, commit_sha,"
                  + " status, created_at, trigger_type, config_path) values (?, 'schema-probe', ?,"
                  + " ?, 'main', '0', 'QUEUED', current_timestamp, 'POST_RECEIVE',"
                  + " '.config/qits/ci-post-receive.yml')")) {
        run.setString(1, "identity-probe-named");
        run.setString(2, "qits");
        run.setString(3, "qits-blobstore");
        run.executeUpdate();
        run.setString(1, "identity-probe-unnamed");
        run.setString(2, null);
        run.setString(3, null);
        run.executeUpdate();
      }
      connection.rollback();
    }
  }

  @Test
  public void theReleaseDecisionColumnsAreNullableAndTakeBothArms() throws SQLException {
    // V30 (qits-640). Three nullable columns on the owed row: an owed row has no decision yet, an
    // `always` row states no publish policy, and every row settled before V30 carries none of them.
    // Written and rolled back rather than described, so the lineage is proven to accept a decided
    // if-changed row and a row that states nothing.
    assertEquals("character varying", columnType("ci_release_announcement", "publish"));
    assertEquals("character varying", columnType("ci_release_announcement", "decision"));
    assertEquals("character varying", columnType("ci_release_announcement", "unchanged_since"));
    // V48 (qits-3598): the UNCHANGED decision's own announcement marker, nullable — every row
    // settled before it reads null, which is what makes it owed to the boot sweep.
    assertEquals(
        "timestamp with time zone", columnType("ci_release_announcement", "unchanged_announced_at"));
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement row =
          connection.prepareStatement(
              "insert into ci_release_announcement (id, run_id, repo_id, version, package_type,"
                  + " package_name, artifact_index, finished_at, created_at, publish, decision,"
                  + " unchanged_since) values (?, ?, 'schema-probe',"
                  + " '2026.1002.1', 'maven', 'eu.wohlben.qits:probe', 0, current_timestamp,"
                  + " current_timestamp, ?, ?, ?)")) {
        // The id doubles as the run id: (run_id, package_type, package_name) is unique (V3).
        row.setString(1, "decision-probe-unchanged");
        row.setString(2, "decision-probe-unchanged");
        row.setString(3, "if-changed");
        row.setString(4, "UNCHANGED");
        row.setString(5, "2026.1001.162201");
        row.executeUpdate();
        row.setString(1, "decision-probe-silent");
        row.setString(2, "decision-probe-silent");
        row.setString(3, null);
        row.setString(4, null);
        row.setString(5, null);
        row.executeUpdate();
      }
      connection.rollback();
    }
  }

  @Test
  public void theReportTableIsKeyedByRunStepAndKind() throws SQLException {
    // V33 (qits-983). The payload and the highlights are text, the id a uuid, and the triple is
    // unique — a second row for the same (run, step, kind) is refused, which is what makes "the"
    // report of a kind on a step one row and the store's replace a replace.
    assertEquals("uuid", columnType("ci_report", "id"));
    assertEquals("text", columnType("ci_report", "payload"));
    assertEquals("text", columnType("ci_report", "highlights"));
    assertEquals("timestamp with time zone", columnType("ci_report", "submitted_at"));
    assertTrue(constraints("ci_report", 'u').contains("uq_ci_report_run_step_kind"));
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      String insert =
          "insert into ci_report (id, run_id, step_index, kind, kind_version, payload, highlights,"
              + " payload_bytes, submitted_at) values (cast(? as uuid), 'schema-probe', 0,"
              + " 'coverage', 1, '{}', '[]', 2, current_timestamp)";
      try (PreparedStatement row = connection.prepareStatement(insert)) {
        row.setString(1, "00000000-0000-0000-0000-000000000983");
        row.executeUpdate();
      }
      try (PreparedStatement again = connection.prepareStatement(insert)) {
        // A different id, so it is the triple and not the primary key that refuses it.
        again.setString(1, "00000000-0000-0000-0000-000000000984");
        SQLException refused = null;
        try {
          again.executeUpdate();
        } catch (SQLException e) {
          refused = e;
        }
        assertTrue(refused != null, "a second (run, step, kind) row must be refused");
      }
      connection.rollback();
    }
  }

  @Test
  public void aSlotHoldIsOneRowPerLeaseAndOnePerReleaseRequest() throws SQLException {
    // V42 (epic qits-732). The lease id is the key, the request is unique, and the types are
    // ci_run's for the same values; the run gains continued_from_run_id, nullable.
    assertEquals("uuid", columnType("ci_slot_hold", "lease_id"));
    assertEquals("uuid", columnType("ci_slot_hold", "target_id"));
    assertEquals("character varying", columnType("ci_slot_hold", "held_from_run_id"));
    assertEquals("timestamp with time zone", columnType("ci_slot_hold", "expires_at"));
    assertEquals("character varying", columnType("ci_run", "continued_from_run_id"));
    assertEquals(List.of(), constraints("ci_slot_hold", 'f'), "no foreign key, to ci_run or else");
    try (Connection connection = ci.getConnection()) {
      connection.setAutoCommit(false);
      String insert =
          "insert into ci_slot_hold (lease_id, repo_id, release_request_id, held_from_run_id,"
              + " daemon_id, merged_sha, held_at, expires_at) values (cast(? as uuid),"
              + " 'schema-probe', 'rr-1', 'run-1', 'ci-daemon-1', 'b', current_timestamp,"
              + " current_timestamp)";
      try (PreparedStatement row = connection.prepareStatement(insert)) {
        row.setString(1, "00000000-0000-4000-8000-000000000732");
        row.executeUpdate();
      }
      try (PreparedStatement again = connection.prepareStatement(insert)) {
        again.setString(1, "00000000-0000-4000-8000-000000000733");
        SQLException refused = null;
        try {
          again.executeUpdate();
        } catch (SQLException e) {
          refused = e;
        }
        assertTrue(refused != null, "a second hold of one request must be refused");
      }
      connection.rollback();
    }
  }

  private List<String> constraints(String table, char type) throws SQLException {
    List<String> names = new ArrayList<>();
    try (Connection connection = ci.getConnection();
        PreparedStatement query =
            connection.prepareStatement(
                "select c.conname from pg_constraint c"
                    + " join pg_class t on t.oid = c.conrelid"
                    + " where t.relname = ? and c.contype = ?"
                    + " order by c.conname")) {
      query.setString(1, table);
      query.setString(2, String.valueOf(type));
      try (ResultSet found = query.executeQuery()) {
        while (found.next()) {
          names.add(found.getString(1));
        }
      }
    }
    return names;
  }

  private String columnType(String table, String column) throws SQLException {
    try (Connection connection = ci.getConnection();
        PreparedStatement query =
            connection.prepareStatement(
                "select data_type from information_schema.columns"
                    + " where table_schema = current_schema()"
                    + " and table_name = ? and column_name = ?")) {
      query.setString(1, table);
      query.setString(2, column);
      try (ResultSet found = query.executeQuery()) {
        return found.next() ? found.getString(1) : null;
      }
    }
  }
}
