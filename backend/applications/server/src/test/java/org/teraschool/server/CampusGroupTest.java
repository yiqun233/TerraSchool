package org.teraschool.server;

import static org.assertj.core.api.Assertions.*;
import static org.teraschool.server.EngineeringTest.update;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.teraschool.organization.api.*;

/**
 * 第二批 2B 的真实 PostgreSQL 集成：学校内校区分组、单组归组、停用不联动校区和逐项结果。
 *
 * <p>每个用例使用独立租户/学校，避免依赖执行顺序；分组是业务分组，不是城市字典的地理大区。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CampusGroupTest {
  static final String PASSWORD = "campus-group-" + UUID.randomUUID();

  @Autowired CampusGroups groups;
  @Autowired CampusLifecycle campuses;
  @Autowired OrganizationQueries queries;

  UUID tenant;
  UUID school;
  UUID otherSchool;
  UUID campusA;
  UUID campusB;
  UUID campusC;
  UUID otherCampus;
  UUID maintainer;
  UUID reader;

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    EngineeringTest.config(r);
  }

  @BeforeEach
  void seed() throws Exception {
    tenant = UUID.randomUUID();
    school = UUID.randomUUID();
    otherSchool = UUID.randomUUID();
    campusA = UUID.randomUUID();
    campusB = UUID.randomUUID();
    campusC = UUID.randomUUID();
    otherCampus = UUID.randomUUID();
    maintainer = UUID.randomUUID();
    reader = UUID.randomUUID();
    update("insert into identity.tenant(id,name) values (?, '校区分组测试机构')", tenant);
    for (var id : List.of(school, otherSchool))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
              + " (?,?,?,'SCHOOL','分组测试学校')",
          id,
          tenant,
          id);
    for (var id : List.of(campusA, campusB, campusC))
      update(
          "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
              + " (?,?,?,'CAMPUS','分组测试校区')",
          id,
          tenant,
          school);
    update(
        "insert into organization.unit(id,tenant_id,school_id,kind,name) values"
            + " (?,?,?,'CAMPUS','他校校区')",
        otherCampus,
        tenant,
        otherSchool);
    for (var id : List.of(maintainer, reader))
      update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          id,
          tenant,
          "campus-group-" + id,
          PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(PASSWORD));
    for (var schoolId : List.of(school, otherSchool))
      update(
          "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
              + " values (?,?,?,'ORGANIZATION_READ','ALLOW')",
          maintainer,
          tenant,
          schoolId);
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'ORGANIZATION_MAINTAIN','ALLOW')",
        maintainer,
        tenant,
        school);
    update(
        "insert into identity.account_permission(account_id,tenant_id,school_id,action,effect)"
            + " values (?,?,?,'ORGANIZATION_READ','ALLOW')",
        reader,
        tenant,
        school);
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken(
                EngineeringTest.principal(maintainer), null, List.of()));
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  <T> T asActor(UUID account, Supplier<T> work) {
    var old = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            EngineeringTest.principal(account), null, List.of()));
    SecurityContextHolder.setContext(context);
    try {
      return work.get();
    } finally {
      SecurityContextHolder.setContext(old);
    }
  }

  <T> T asMaintainer(Supplier<T> work) {
    return asActor(maintainer, work);
  }

  CampusGroups.CampusGroupView create(String name) {
    return asMaintainer(
        () -> groups.create(school, new CampusGroups.CampusGroupCreate(UUID.randomUUID(), name)));
  }

  static CampusGroups.CampusGroupMember member(UUID campus, long version) {
    return new CampusGroups.CampusGroupMember(campus, version);
  }

  OrganizationQueries.SchoolOverview overview() {
    return queries.overview().schools().stream()
        .filter(item -> item.id().equals(school))
        .findFirst()
        .orElseThrow();
  }

  long active(UUID campus) throws Exception {
    try (var c = EngineeringTest.admin();
        var s = c.prepareStatement("select active from organization.unit where id=?")) {
      s.setObject(1, campus);
      var r = s.executeQuery();
      r.next();
      return r.getBoolean(1) ? 1 : 0;
    }
  }

  long failureCount(String action, String code) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.operation_failure where action=? and code=?")) {
      s.setString(1, action);
      s.setString(2, code);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  long auditCount(String action, UUID resource) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select count(*) from audit.business_event where action=? and resource_id=?")) {
      s.setString(1, action);
      s.setObject(2, resource);
      var r = s.executeQuery();
      r.next();
      return r.getLong(1);
    }
  }

  String storedFingerprint(UUID requestId) throws Exception {
    try (var c = EngineeringTest.admin();
        var s =
            c.prepareStatement(
                "select fingerprint from organization.campus_batch_request"
                    + " where tenant_id=? and actor_id=? and request_id=?")) {
      s.setObject(1, tenant);
      s.setObject(2, maintainer);
      s.setObject(3, requestId);
      var r = s.executeQuery();
      assertThat(r.next()).isTrue();
      return r.getString(1);
    }
  }

  @Test
  void createIsIdempotentAndRenameKeepsOriginalCreateResult() throws Exception {
    var request = UUID.randomUUID();
    var first =
        asMaintainer(
            () -> groups.create(school, new CampusGroups.CampusGroupCreate(request, "东区")));
    assertThat(first.schoolId()).isEqualTo(school);
    assertThat(first.name()).isEqualTo("东区");
    assertThat(first.active()).isTrue();
    assertThat(first.version()).isZero();
    assertThat(first.campusIds()).isEmpty();

    assertThat(
            asMaintainer(
                () -> groups.create(school, new CampusGroups.CampusGroupCreate(request, "东区"))))
        .isEqualTo(first);
    assertThatThrownBy(
            () ->
                asMaintainer(
                    () ->
                        groups.create(
                            school, new CampusGroups.CampusGroupCreate(request, "同名不同参数"))))
        .isInstanceOf(OrganizationConflict.class)
        .hasMessage("IDEMPOTENCY_MISMATCH");

    var renamed =
        asMaintainer(
            () -> groups.rename(first.id(), new CampusGroups.CampusGroupUpdate(0L, "东区新名")));
    assertThat(renamed.name()).isEqualTo("东区新名");
    assertThat(renamed.version()).isEqualTo(1);
    var replay =
        asMaintainer(
            () -> groups.create(school, new CampusGroups.CampusGroupCreate(request, "东区")));
    // 与组织节点创建一致：重放返回最初创建结果，不把后来的改名状态冒充首次响应。
    assertThat(replay.name()).isEqualTo("东区");
    assertThat(replay.version()).isZero();

    assertThat(overview().campusGroups())
        .singleElement()
        .satisfies(
            group -> {
              assertThat(group.id()).isEqualTo(first.id());
              assertThat(group.name()).isEqualTo("东区新名");
            });
    assertThat(auditCount("ORGANIZATION_CAMPUS_GROUP_CREATE", first.id())).isEqualTo(1);
    assertThat(auditCount("ORGANIZATION_CAMPUS_GROUP_UPDATE", first.id())).isEqualTo(1);
  }

  @Test
  void deactivationKeepsCampusStatusAndMembershipStableAndRejectsNewJoins() throws Exception {
    var east = create("东区");
    var west = create("西区");
    var joined =
        asMaintainer(
            () ->
                groups.assign(
                    school,
                    new CampusGroups.CampusGroupAssignment(
                        "JOIN", List.of(member(campusA, 0L), member(campusB, 0L)), east.id())));
    assertThat(joined.succeeded()).isEqualTo(2);
    assertThat(joined.failed()).isZero();
    assertThat(joined.items())
        .allSatisfy(
            item -> {
              assertThat(item.ok()).isTrue();
              assertThat(item.version()).isEqualTo(1);
              assertThat(item.groupId()).isEqualTo(east.id());
            });
    assertThat(overview().campuses())
        .filteredOn(item -> item.id().equals(campusA) || item.id().equals(campusB))
        .allSatisfy(item -> assertThat(item.active()).isTrue());
    assertThat(overview().campusGroups())
        .filteredOn(group -> group.id().equals(east.id()))
        .singleElement()
        .satisfies(
            group -> assertThat(group.campusIds()).containsExactlyInAnyOrder(campusA, campusB));

    var stopped =
        asMaintainer(
            () -> groups.changeStatus(east.id(), new CampusGroups.CampusGroupStatus(0L, false)));
    assertThat(stopped.active()).isFalse();
    assertThat(stopped.version()).isEqualTo(1);
    // 停用分组不改校区自身状态，也不清空成员；旧分组仍然可读。
    assertThat(active(campusA)).isEqualTo(1);
    assertThat(active(campusB)).isEqualTo(1);
    assertThat(asMaintainer(() -> groups.list(school, false)))
        .extracting(CampusGroups.CampusGroupView::id)
        .containsExactly(west.id());
    assertThat(asMaintainer(() -> groups.list(school, true)))
        .filteredOn(group -> group.id().equals(east.id()))
        .singleElement()
        .satisfies(
            group -> assertThat(group.campusIds()).containsExactlyInAnyOrder(campusA, campusB));
    // 分组停用后，已是成员的校区再用同一目标重放仍按幂等成功返回，不把稳定成员关系说成未生效。
    assertThat(
            asMaintainer(
                    () ->
                        groups.assign(
                            school,
                            new CampusGroups.CampusGroupAssignment(
                                "JOIN", List.of(member(campusA, 1L)), east.id())))
                .items())
        .singleElement()
        .satisfies(item -> assertThat(item.ok()).isTrue());

    var blocked =
        asMaintainer(
            () ->
                groups.assign(
                    school,
                    new CampusGroups.CampusGroupAssignment(
                        "JOIN", List.of(member(campusC, 0L)), east.id())));
    assertThat(blocked.failed()).isEqualTo(1);
    assertThat(blocked.items())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.ok()).isFalse();
              assertThat(item.code()).isEqualTo("GROUP_INACTIVE");
            });
    assertThat(overview().campusGroups())
        .filteredOn(group -> group.id().equals(east.id()))
        .singleElement()
        .satisfies(group -> assertThat(group.campusIds()).doesNotContain(campusC));

    var restarted =
        asMaintainer(
            () -> groups.changeStatus(east.id(), new CampusGroups.CampusGroupStatus(1L, true)));
    assertThat(restarted.active()).isTrue();
    assertThat(restarted.version()).isEqualTo(2);
    var moved =
        asMaintainer(
            () ->
                groups.assign(
                    school,
                    new CampusGroups.CampusGroupAssignment(
                        "ADJUST", List.of(member(campusA, 1L), member(campusC, 0L)), west.id())));
    assertThat(moved.succeeded()).isEqualTo(2);
    assertThat(overview().campusGroups())
        .filteredOn(group -> group.id().equals(west.id()))
        .singleElement()
        .satisfies(
            group -> assertThat(group.campusIds()).containsExactlyInAnyOrder(campusA, campusC));
    var removed =
        asMaintainer(
            () ->
                groups.assign(
                    school,
                    new CampusGroups.CampusGroupAssignment(
                        "REMOVE", List.of(member(campusB, 1L)), null)));
    assertThat(removed.succeeded()).isEqualTo(1);
    assertThat(overview().campusGroups())
        .filteredOn(group -> group.id().equals(east.id()))
        .singleElement()
        .satisfies(group -> assertThat(group.campusIds()).isEmpty());
    // 价格映射当前不实现；分组身份在停用、成员调整后保持不变，后续价格可继续引用同一 id。
    assertThat(asMaintainer(() -> groups.list(school, true)))
        .filteredOn(group -> group.id().equals(east.id()))
        .singleElement()
        .satisfies(group -> assertThat(group.id()).isEqualTo(east.id()));
  }

  @Test
  void assignmentReportsPerItemVersionConflictsAndReauthorizesEachItem() throws Exception {
    var east = create("东区");
    var west = create("西区");
    assertThat(
            asMaintainer(
                    () ->
                        groups.assign(
                            school,
                            new CampusGroups.CampusGroupAssignment(
                                "JOIN", List.of(member(campusA, 0L)), east.id())))
                .succeeded())
        .isEqualTo(1);

    var stale =
        asMaintainer(
            () ->
                groups.assign(
                    school,
                    new CampusGroups.CampusGroupAssignment(
                        "ADJUST", List.of(member(campusA, 0L)), west.id())));
    assertThat(stale.items())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.ok()).isFalse();
              assertThat(item.code()).isEqualTo("VERSION_CONFLICT");
            });
    assertThat(overview().campusGroups())
        .filteredOn(group -> group.id().equals(east.id()))
        .singleElement()
        .satisfies(group -> assertThat(group.campusIds()).containsExactly(campusA));

    var noop =
        asMaintainer(
            () ->
                groups.assign(
                    school,
                    new CampusGroups.CampusGroupAssignment(
                        "JOIN", List.of(member(campusA, 0L)), east.id())));
    assertThat(noop.items())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.ok()).isTrue();
              // 已在目标分组时幂等成功，不因旧版本再次递增版本。
              assertThat(item.version()).isEqualTo(1);
            });
    assertThat(auditCount("ORGANIZATION_CAMPUS_GROUP_MEMBERS", campusA)).isEqualTo(1);

    var mixed =
        asMaintainer(
            () ->
                groups.assign(
                    school,
                    new CampusGroups.CampusGroupAssignment(
                        "ADJUST",
                        List.of(member(campusA, 1L), member(campusB, 0L), member(otherCampus, 0L)),
                        west.id())));
    assertThat(mixed.total()).isEqualTo(3);
    assertThat(mixed.succeeded()).isEqualTo(2);
    assertThat(mixed.failed()).isEqualTo(1);
    assertThat(mixed.items())
        .filteredOn(item -> item.campusId().equals(otherCampus))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.ok()).isFalse();
              assertThat(item.code()).isEqualTo("ACCESS_DENIED");
            });
    assertThat(overview().campusGroups())
        .filteredOn(group -> group.id().equals(west.id()))
        .singleElement()
        .satisfies(
            group -> assertThat(group.campusIds()).containsExactlyInAnyOrder(campusA, campusB));
  }

  @Test
  void readerCanListButCannotCreateAndForeignSchoolGroupIsNotAssignable() throws Exception {
    var east = create("东区");
    var foreignGroup = UUID.randomUUID();
    update(
        "insert into organization.campus_group(id,tenant_id,school_id,name) values (?,?,?,'他校分组')",
        foreignGroup,
        tenant,
        otherSchool);

    assertThat(asActor(reader, () -> groups.list(school, true)))
        .extracting(CampusGroups.CampusGroupView::id)
        .containsExactly(east.id());
    assertThatThrownBy(
            () ->
                asActor(
                    reader,
                    () ->
                        groups.create(
                            school,
                            new CampusGroups.CampusGroupCreate(UUID.randomUUID(), "读者不能建"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asActor(
                    reader,
                    () ->
                        groups.assign(
                            school,
                            new CampusGroups.CampusGroupAssignment(
                                "JOIN", List.of(member(campusB, 0L)), east.id()))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(
            () ->
                asMaintainer(
                    () ->
                        groups.create(
                            otherSchool,
                            new CampusGroups.CampusGroupCreate(UUID.randomUUID(), "越校建组"))))
        .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(failureCount("ORGANIZATION_CAMPUS_GROUP_CREATE", "ACCESS_DENIED"))
        .isGreaterThanOrEqualTo(1);

    var foreign =
        asMaintainer(
            () ->
                groups.assign(
                    school,
                    new CampusGroups.CampusGroupAssignment(
                        "JOIN", List.of(member(campusB, 0L)), foreignGroup)));
    assertThat(foreign.items())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.ok()).isFalse();
              assertThat(item.code()).isEqualTo("GROUP_NOT_FOUND");
            });
    assertThat(overview().campusGroups())
        .filteredOn(group -> group.id().equals(east.id()))
        .singleElement()
        .satisfies(group -> assertThat(group.campusIds()).isEmpty());
  }

  @Test
  void filteredBatchByGroupOnlyTouchesThatGroupAndUngroupedStaysExplicit() throws Exception {
    var east = create("东区");
    assertThat(
            asMaintainer(
                    () ->
                        groups.assign(
                            school,
                            new CampusGroups.CampusGroupAssignment(
                                "JOIN",
                                List.of(member(campusA, 0L), member(campusB, 0L)),
                                east.id())))
                .succeeded())
        .isEqualTo(2);

    var byGroup =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(),
            "FILTERED",
            List.of(campusA, campusB),
            school,
            null,
            null,
            false,
            2L,
            east.id(),
            null);
    var stopped = asMaintainer(() -> campuses.batchStatus(byGroup));
    assertThat(stopped.scopeCount()).isEqualTo(2);
    assertThat(stopped.succeeded()).isEqualTo(2);
    assertThat(active(campusA)).isZero();
    assertThat(active(campusB)).isZero();
    // 未分组校区不在该组筛选范围内，不能被同校批量误操作。
    assertThat(active(campusC)).isEqualTo(1);

    var ungrouped =
        new CampusLifecycle.BatchRequest(
            UUID.randomUUID(),
            "FILTERED",
            List.of(campusC),
            school,
            null,
            null,
            false,
            1L,
            null,
            true);
    var stoppedUngrouped = asMaintainer(() -> campuses.batchStatus(ungrouped));
    assertThat(stoppedUngrouped.scopeCount()).isEqualTo(1);
    assertThat(stoppedUngrouped.succeeded()).isEqualTo(1);
    assertThat(active(campusC)).isZero();
    // 已归组校区仍保持上一批的停用状态，未被“未分组”范围重新解析进去。
    assertThat(active(campusA)).isZero();
    assertThat(active(campusB)).isZero();
  }

  @Test
  void filteredBatchWithoutGroupKeepsV125Fingerprint() throws Exception {
    var requestId = UUID.randomUUID();
    var ids = List.of(campusA, campusB);
    // 先停用未选的校区，让“只看可用”筛选恰好只命中 A/B，避免用分组条件干扰旧摘要。
    update("update organization.unit set active=false where id=?", campusC);
    var canonical =
        "mode=FILTERED\ncampusIds="
            + ids.stream().sorted().toList()
            + "\nschoolId="
            + school
            + "\nsearch=\ncurrentActive=true\ntargetActive=false\nexpectedCount=2";
    var legacyFingerprint =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));

    var first =
        asMaintainer(
            () ->
                campuses.batchStatus(
                    new CampusLifecycle.BatchRequest(
                        requestId, "FILTERED", ids, school, null, true, false, 2L)));
    assertThat(first.succeeded()).isEqualTo(2);
    // 没有分组条件时仍按 V125 原摘要写入，旧请求重放不会因新增字段被误判为换参。
    assertThat(storedFingerprint(requestId)).isEqualTo(legacyFingerprint);
  }
}
