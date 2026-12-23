package org.teraschool.server.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;

/** 数据导出审计：跨账号查询导出任务、类型与状态中文、审计查询导出留痕与 CSV。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExportAuditTest extends AuditFixture {

  static final UUID TENANT = UUID.randomUUID();
  static final UUID SCHOOL = UUID.randomUUID();
  static final UUID FOREIGN = UUID.randomUUID();
  static final UUID ACCOUNT = UUID.randomUUID();
  static final UUID OUTSIDER = UUID.randomUUID();
  static final UUID OTHER_ACTOR = UUID.randomUUID();

  @Autowired AuditCenterQueries audit;

  @BeforeAll
  static void seed() throws Exception {
    seedTenant(TENANT, SCHOOL, ACCOUNT, OUTSIDER, "导出");
    update(
        "insert into infra.export_task(id,tenant_id,owner_account_id,school_id,principal_name,request_id,"
            + "request_hash,status,expires_at,export_type,row_count,created_at,finished_at,content)"
            + " values (?,?,?,?,'导出审计员',?,?,'COMPLETED',cast(? as timestamptz),'STUDENT',12,"
            + "cast(? as timestamptz),cast(? as timestamptz),decode('414243','hex'))",
        UUID.randomUUID(),
        TENANT,
        ACCOUNT,
        SCHOOL,
        UUID.randomUUID(),
        "hash-student",
        java.time.OffsetDateTime.now().plusDays(1).toString(),
        "2026-12-09T09:00:00+08:00",
        "2026-12-09T09:01:00+08:00");
    update(
        "insert into infra.export_task(id,tenant_id,owner_account_id,school_id,principal_name,request_id,"
            + "request_hash,status,expires_at,export_type,row_count,created_at)"
            + " values (?,?,?,?,'导出审计员',?,?,'FAILED',cast(? as timestamptz),'RECEIPTS',0,"
            + "cast(? as timestamptz))",
        UUID.randomUUID(),
        TENANT,
        ACCOUNT,
        SCHOOL,
        UUID.randomUUID(),
        "hash-receipts",
        "2026-12-20T00:00:00+08:00",
        "2026-12-09T10:00:00+08:00");
  }

  @Test
  void exportTasksShowOwnerTypeStatusAndRowCount() {
    var page =
        as(ACCOUNT, () -> audit.exportTasks(SCHOOL, null, null, "2026-12-01", "2026-12-12", 0, 20));
    assertThat(page.items().stream().filter(row -> "TASK".equals(row.source())).count())
        .isEqualTo(2);
    var student =
        page.items().stream()
            .filter(row -> "STUDENT".equals(row.exportType()))
            .findFirst()
            .orElseThrow();
    assertThat(student.exportTypeLabel()).isEqualTo("学员");
    assertThat(student.statusLabel()).isEqualTo("已完成");
    assertThat(student.rowCount()).isEqualTo(12);
    assertThat(student.ownerName()).isEqualTo("导出审计员");
    assertThat(student.schoolName()).isEqualTo("导出学校");
    assertThat(student.source()).isEqualTo("TASK");
    assertThat(student.finishedAt()).isNotNull();
    var receipts =
        page.items().stream()
            .filter(row -> "RECEIPTS".equals(row.exportType()))
            .findFirst()
            .orElseThrow();
    assertThat(receipts.exportTypeLabel()).isEqualTo("收款");
    assertThat(receipts.statusLabel()).isEqualTo("失败");
    assertThat(receipts.finishedAt()).isNull();
  }

  @Test
  void statusAndActorFiltersWorkAndOutsiderIsDenied() {
    var failed =
        as(
            ACCOUNT,
            () -> audit.exportTasks(SCHOOL, null, "failed", "2026-12-01", "2026-12-12", 0, 20));
    assertThat(failed.items()).hasSize(1);
    assertThat(failed.items().getFirst().exportType()).isEqualTo("RECEIPTS");
    var byActor =
        as(
            ACCOUNT,
            () -> audit.exportTasks(SCHOOL, ACCOUNT, null, "2026-12-01", "2026-12-12", 0, 20));
    assertThat(byActor.items().stream().filter(row -> "TASK".equals(row.source())).count())
        .isEqualTo(2);
    var otherActor =
        as(
            ACCOUNT,
            () -> audit.exportTasks(SCHOOL, OTHER_ACTOR, null, "2026-12-01", "2026-12-12", 0, 20));
    assertThat(otherActor.items()).isEmpty();
    assertThatThrownBy(
            () -> as(OUTSIDER, () -> audit.exportTasks(SCHOOL, null, null, null, null, 0, 20)))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(
            () -> as(ACCOUNT, () -> audit.exportTasks(FOREIGN, null, null, null, null, 0, 20)))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该校审计查询权限");
  }

  @Test
  void csvExportRecordsItselfAndAppearsInLaterQueries() throws Exception {
    // 导出动作自身会写一条当天的审计事件，查询窗口必须覆盖当天，不能写死历史日期。
    var today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
    var from = today.minusDays(7).toString();
    var to = today.plusDays(1).toString();
    var export = as(ACCOUNT, () -> audit.exportTasksCsv(null, null, null, from, to));
    assertThat(export.csv()).startsWith(String.valueOf((char) 0xFEFF)).contains("发起人", "类型", "来源");
    assertThat(export.fileName()).endsWith(".csv");
    try (var c = admin();
        var s =
            c.prepareStatement(
                "select count(*) as total from audit.query_event where tenant_id=? and action='AUDIT_EXPORTED' and domain='EXPORT_TASK'")) {
      s.setObject(1, TENANT);
      try (var r = s.executeQuery()) {
        r.next();
        assertThat(r.getInt("total")).isGreaterThanOrEqualTo(1);
      }
    }
    var after = as(ACCOUNT, () -> audit.exportTasks(null, null, null, from, to, 0, 20));
    assertThat(after.items()).anyMatch(row -> "AUDIT".equals(row.source()));
    assertThatThrownBy(
            () ->
                as(
                    ACCOUNT,
                    () -> audit.exportTasksCsv(null, null, null, "2024-01-01", "2026-12-12")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("查询区间不能超过 366 天");
  }
}
