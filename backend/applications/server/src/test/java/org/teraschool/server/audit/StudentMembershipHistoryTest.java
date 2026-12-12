package org.teraschool.server.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;

/** 学员进班及转退历史：进班、整班转班、审批退班的行与原因，以及学校隔离、导出留痕。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StudentMembershipHistoryTest extends AuditFixture {

  static final UUID TENANT = UUID.randomUUID();
  static final UUID SCHOOL = UUID.randomUUID();
  static final UUID FOREIGN = UUID.randomUUID();
  static final UUID ACCOUNT = UUID.randomUUID();
  static final UUID OUTSIDER = UUID.randomUUID();
  static final UUID STUDENT = UUID.randomUUID();
  static final UUID CURRICULUM = UUID.randomUUID();
  static final UUID CLASS_A = UUID.randomUUID();
  static final UUID CLASS_B = UUID.randomUUID();
  static final UUID ENROLLMENT = UUID.randomUUID();
  static final UUID APPROVAL = UUID.randomUUID();

  @Autowired AuditCenterQueries audit;

  @BeforeAll
  static void seed() throws Exception {
    seedTenant(TENANT, SCHOOL, ACCOUNT, OUTSIDER, "进班");
    update(
        "insert into archive.student(id,tenant_id,student_no,name,sex,school_id) values (?,?,?,?,'FEMALE',?)",
        STUDENT,
        TENANT,
        "AUDIT-M001",
        "进班学员",
        SCHOOL);
    update(
        "insert into product.curriculum(id,tenant_id,school_id,name) values (?,?,?,?)",
        CURRICULUM,
        TENANT,
        SCHOOL,
        "数学");
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        CLASS_A,
        TENANT,
        SCHOOL,
        CURRICULUM,
        "数学甲班");
    update(
        "insert into teaching.class(id,tenant_id,school_id,curriculum_id,name) values (?,?,?,?,?)",
        CLASS_B,
        TENANT,
        SCHOOL,
        CURRICULUM,
        "数学乙班");
    update(
        "insert into enrollment.enrollment(id,tenant_id,school_id,student_id,product_id,price_version_id,"
            + "curriculum_name,product_name,price,hours,settlement_mode,status)"
            + " values (?,?,?,?,?,?,'数学','数学年度',1200,12,0,'ACTIVE')",
        ENROLLMENT,
        TENANT,
        SCHOOL,
        STUDENT,
        UUID.randomUUID(),
        UUID.randomUUID());
    update(
        "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active,left_on,left_kind,left_reason)"
            + " values (?,?,?,'2026-09-01',false,'2026-11-01','TRANSFERRED','整班转班')",
        TENANT,
        ENROLLMENT,
        CLASS_A);
    update(
        "insert into teaching.enrollment_class(tenant_id,enrollment_id,class_id,joined_on,active) values (?,?,?,'2026-11-01',true)",
        TENANT,
        ENROLLMENT,
        CLASS_B);
    update(
        "insert into approval.request(id,tenant_id,school_id,action,enrollment_id,amount,reason,status,requested_by,decided_by,decided_at)"
            + " values (?,?,?,'ENROLLMENT_TRANSFER',?,0,'家长申请转班','APPROVED',?,?,cast(? as timestamptz))",
        APPROVAL,
        TENANT,
        SCHOOL,
        ENROLLMENT,
        ACCOUNT,
        OUTSIDER,
        "2026-11-01T09:00:00+08:00");
    update(
        "insert into teaching.class_transfer(id,tenant_id,enrollment_id,from_class_id,to_class_id,approval_id,reason,actor_id,created_at)"
            + " values (?,?,?,?,?,?,?,?,cast(? as timestamptz))",
        UUID.randomUUID(),
        TENANT,
        ENROLLMENT,
        CLASS_A,
        CLASS_B,
        APPROVAL,
        "家长申请转班",
        ACCOUNT,
        "2026-11-01T10:00:00+08:00");
    update(
        "insert into teaching.class_withdrawal(id,tenant_id,enrollment_id,class_id,approval_id,reason,actor_id,created_at)"
            + " values (?,?,?,?,?,?,?,cast(? as timestamptz))",
        UUID.randomUUID(),
        TENANT,
        ENROLLMENT,
        CLASS_B,
        APPROVAL,
        "家长申请退班",
        ACCOUNT,
        "2026-12-05T10:00:00+08:00");
  }

  @Test
  void historyShowsJoinTransferAndWithdrawWithReasons() {
    var rows =
        as(ACCOUNT, () -> audit.studentMemberships(STUDENT, SCHOOL, "2026-08-01", "2026-12-12"));
    assertThat(rows)
        .extracting(AuditCenterQueries.StudentMembership::kind)
        .contains("进班", "转班", "退班");
    var transfer = rows.stream().filter(row -> "转班".equals(row.kind())).findFirst().orElseThrow();
    assertThat(transfer.className()).isEqualTo("数学甲班 → 数学乙班");
    assertThat(transfer.method()).isEqualTo("整班转班");
    assertThat(transfer.reason()).isEqualTo("家长申请转班");
    assertThat(transfer.studentName()).isEqualTo("进班学员");
    assertThat(transfer.actorName()).isEqualTo("进班审计员");
    var withdrawn = rows.stream().filter(row -> "退班".equals(row.kind())).findFirst().orElseThrow();
    assertThat(withdrawn.method()).isEqualTo("审批退班");
    assertThat(withdrawn.reason()).isEqualTo("家长申请退班");
    assertThat(withdrawn.className()).isEqualTo("数学乙班");
  }

  @Test
  void membershipQueryRequiresStudentAndSchoolPermission() {
    assertThatThrownBy(
            () ->
                as(
                    ACCOUNT,
                    () -> audit.studentMemberships(null, SCHOOL, "2026-08-01", "2026-12-12")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("请指定学员");
    assertThatThrownBy(
            () ->
                as(
                    ACCOUNT,
                    () -> audit.studentMemberships(STUDENT, FOREIGN, "2026-08-01", "2026-12-12")))
        .isInstanceOf(AccessDeniedException.class)
        .hasMessageContaining("无该校审计查询权限");
    assertThatThrownBy(
            () ->
                as(
                    OUTSIDER,
                    () -> audit.studentMemberships(STUDENT, SCHOOL, "2026-08-01", "2026-12-12")))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void exportCsvKeepsBomAndRecordsAuditRow() throws Exception {
    var export =
        as(
            ACCOUNT,
            () -> audit.exportStudentMemberships(STUDENT, SCHOOL, "2026-08-01", "2026-12-12"));
    assertThat(export.csv()).startsWith(String.valueOf((char) 0xFEFF)).contains("方式", "原因");
    assertThat(export.fileName()).contains("转退历史");
    try (var c = admin();
        var s =
            c.prepareStatement(
                "select count(*) as total from audit.query_event where tenant_id=? and action='AUDIT_EXPORTED' and domain='MEMBERSHIP'")) {
      s.setObject(1, TENANT);
      try (var r = s.executeQuery()) {
        r.next();
        assertThat(r.getInt("total")).isGreaterThanOrEqualTo(1);
      }
    }
    assertThatThrownBy(
            () ->
                as(
                    ACCOUNT,
                    () -> audit.studentMemberships(STUDENT, SCHOOL, "2024-01-01", "2026-12-12")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("查询区间不能超过 366 天");
  }
}
