package org.teraschool.organization.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.AuditSubject;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.OrganizationConflict;
import org.teraschool.organization.api.ResourceManagement.Kind;
import org.teraschool.organization.api.ResourceManagement.ResourceOption;
import org.teraschool.organization.api.ResourceManagement.ResourcePage;
import org.teraschool.organization.api.ResourceManagement.ResourceView;
import org.teraschool.organization.api.RoomAdjustmentNotice;
import org.teraschool.organization.api.RoomAdministration;
import org.teraschool.organization.api.RoomCapacityProjection;
import org.teraschool.platform.api.FailureAudit;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 教室组合检索、容量/生命周期预览和按所选教室的批量维护。
 *
 * <p>每间教室的写入仍走 organization.room 的版本条件、机构授权锁和资源审计；批量请求只负责范围、逐项结果、
 * 幂等重放和逐项失败审计，不把多个教室合并成一个大事务。容量与启停/有效期分别使用独立令牌，执行时按同一教室 版本和全部未来 DRAFT/PUBLISHED
 * 课次重新计算，避免客户端用旧预览绕过新增课次、新增学员或生命周期变化。
 *
 * <p>生命周期写入只通过公开 {@link RoomAdjustmentNotice} 通知教务追加待调整关联，组织代码不直接更新课次表。
 */
@Service
public class RoomMaintenance implements RoomAdministration {
  private static final Set<String> CAPACITY_STATUS =
      Set.of("MAINTAINED", "UNMAINTAINED", "LEGACY_ZERO");

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolWriteGuard schoolGuard;
  private final Resources resources;
  private final CampusResourceAccess campusResourceAccess;
  private final RoomCapacityImpactSupport capacityImpacts;
  private final RoomLifecycleImpactSupport lifecycleImpacts;
  private final List<RoomAdjustmentNotice> adjustmentNotices;
  private final FailureAudit failures;

  public RoomMaintenance(
      CurrentActor actors,
      TenantTransactions tx,
      DSLContext sql,
      SchoolWriteGuard schoolGuard,
      Resources resources,
      CampusResourceAccess campusResourceAccess,
      RoomCapacityImpactSupport capacityImpacts,
      RoomLifecycleImpactSupport lifecycleImpacts,
      List<RoomAdjustmentNotice> adjustmentNotices,
      FailureAudit failures) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schoolGuard = schoolGuard;
    this.resources = resources;
    this.campusResourceAccess = campusResourceAccess;
    this.capacityImpacts = capacityImpacts;
    this.lifecycleImpacts = lifecycleImpacts;
    this.adjustmentNotices = adjustmentNotices;
    this.failures = failures;
  }

  @Override
  public List<ResourceOption> schools(String search) {
    String like = like(search);
    var actor = actors.requireResource("ROOM", false);
    if (actor.schools().isEmpty()) return List.of();
    return tx.execute(
        actor.tenantId(),
        () -> {
          var args = new ArrayList<Object>(actor.schools());
          args.add(like);
          return sql.fetch(
                  "select id,name from organization.unit where kind='SCHOOL' and id in ("
                      + marks(actor.schools().size())
                      + ") and name ilike ? escape '!' order by name,id limit 200",
                  args.toArray())
              .map(
                  row ->
                      new ResourceOption(row.get("id", UUID.class), row.get("name", String.class)));
        });
  }

  @Override
  public List<ResourceOption> campuses(UUID schoolId, String search) {
    String like = like(search);
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var actor = actors.requireResource("ROOM", false);
    if (!actor.schools().contains(schoolId)) throw new AccessDeniedException("学校不可访问");
    return tx.execute(
        actor.tenantId(),
        () -> {
          var scope = campusResourceAccess.filter(actor, "ROOM", "READ", "u.id", "u.school_id");
          var args = new ArrayList<Object>(List.of(schoolId, like));
          args.addAll(scope.args());
          return sql.fetch(
                  "select u.id,u.name from organization.unit u where u.kind='CAMPUS' and u.school_id=?"
                      + " and u.name ilike ? escape '!'"
                      + scope.sql()
                      + " order by u.active desc,u.name,u.id limit 200",
                  args.toArray())
              .map(
                  row ->
                      new ResourceOption(row.get("id", UUID.class), row.get("name", String.class)));
        });
  }

  @Override
  public ResourcePage list(UUID schoolId, RoomFilter filter, int page, int size) {
    if (page < 0 || page > 100000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页超出范围");
    RoomFilter value = filter == null ? RoomFilter.none() : filter;
    String search = value.search() == null ? "" : value.search().strip();
    if (search.length() > 100) throw new IllegalArgumentException("检索条件过长");
    if (value.capacityStatus() != null
        && !CAPACITY_STATUS.contains(value.capacityStatus().strip().toUpperCase(Locale.ROOT)))
      throw new IllegalArgumentException("容量状态无效");
    if (value.minCapacity() != null && (value.minCapacity() < 0 || value.minCapacity() > 100000))
      throw new IllegalArgumentException("最小容量超出范围");
    if (value.maxCapacity() != null && (value.maxCapacity() < 0 || value.maxCapacity() > 100000))
      throw new IllegalArgumentException("最大容量超出范围");
    if (value.minCapacity() != null
        && value.maxCapacity() != null
        && value.minCapacity() > value.maxCapacity())
      throw new IllegalArgumentException("最小容量不能大于最大容量");
    var actor = actors.requireResource("ROOM", false);
    var schools = actor.schools();
    if (schoolId != null) {
      if (!schools.contains(schoolId)) throw new AccessDeniedException("学校不可访问");
      schools = Set.of(schoolId);
    }
    if (schools.isEmpty()) return new ResourcePage(List.of(), page, size, 0);
    var scoped = schools;
    return tx.execute(
        actor.tenantId(),
        () -> {
          var args = new ArrayList<Object>(scoped);
          StringBuilder where =
              new StringBuilder(" where r.school_id in (" + marks(scoped.size()) + ")");
          var campusScope =
              campusResourceAccess.filter(actor, "ROOM", "READ", "r.campus_id", "r.school_id");
          where.append(campusScope.sql());
          args.addAll(campusScope.args());
          if (!search.isEmpty()) {
            where.append(" and (r.name ilike ? escape '!' or r.code ilike ? escape '!')");
            String pattern = like(search);
            args.add(pattern);
            args.add(pattern);
          }
          if (value.campusId() != null) {
            where.append(" and r.campus_id=?");
            args.add(value.campusId());
          }
          if (value.active() != null) {
            where.append(" and r.active=?");
            args.add(value.active());
          }
          if (value.campusMissing() != null) {
            where.append(
                value.campusMissing()
                    ? " and r.campus_id is null"
                    : " and r.campus_id is not null");
          }
          if (value.capacityStatus() != null) {
            switch (value.capacityStatus().strip().toUpperCase(Locale.ROOT)) {
              case "MAINTAINED" -> where.append(" and r.capacity>0");
              case "UNMAINTAINED" -> where.append(" and r.capacity is null");
              default -> where.append(" and r.capacity=0");
            }
          }
          if (value.minCapacity() != null) {
            where.append(" and r.capacity>=?");
            args.add(value.minCapacity());
          }
          if (value.maxCapacity() != null) {
            where.append(" and r.capacity<=?");
            args.add(value.maxCapacity());
          }
          long total =
              sql.fetchOne("select count(*) from organization.room r" + where, args.toArray())
                  .get(0, Long.class);
          args.add(size);
          args.add(page * size);
          var rows =
              sql.fetch(
                      "select "
                          + resources.columns(Kind.ROOM)
                          + " from organization.room r"
                          + where
                          + " order by (select u.name from organization.unit u where u.id=r.campus_id)"
                          + " nulls last,r.name,r.id limit ? offset ?",
                      args.toArray())
                  .map(row -> resources.view(Kind.ROOM, row));
          return new ResourcePage(rows, page, size, total);
        });
  }

  @Override
  public RoomCapacityPreview preview(RoomCapacityPreviewRequest request) {
    if (request == null || request.schoolId() == null)
      throw new IllegalArgumentException("需要学校和教室");
    if (request.roomIds().isEmpty() || request.roomIds().size() > 500)
      throw new IllegalArgumentException("请选择 1–500 间教室");
    if (request.roomIds().stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("教室不能为空");
    if (new HashSet<>(request.roomIds()).size() != request.roomIds().size())
      throw new IllegalArgumentException("教室重复");
    if (request.capacity() != null && (request.capacity() <= 0 || request.capacity() > 100000))
      throw new IllegalArgumentException("容量须为正整数");
    var actor = actors.requireResource("ROOM", true);
    if (!actor.schools().contains(request.schoolId())) throw new AccessDeniedException("学校不可访问");
    var ids = List.copyOf(new HashSet<>(request.roomIds()));
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireResourceInTransaction("ROOM", true);
          if (!verified.schools().contains(request.schoolId()))
            throw new AccessDeniedException("学校不可访问");
          requireScope(verified, request.schoolId(), ids);
          var rows =
              sql.fetch(
                      "select "
                          + resources.columns(Kind.ROOM)
                          + " from organization.room r where r.school_id=? and r.id in ("
                          + marks(ids.size())
                          + ") order by r.name,r.id",
                      concat(request.schoolId(), ids))
                  .map(row -> resources.view(Kind.ROOM, row));
          if (rows.size() != ids.size()) throw new AccessDeniedException("教室不可访问");
          if (request.campusId() != null) requireCampus(request.schoolId(), request.campusId());
          boolean details = canReadTeaching(request.schoolId());
          var items = new ArrayList<RoomCapacityImpact>();
          for (var row : rows) {
            Integer target = request.capacity() == null ? row.capacity() : request.capacity();
            var impact =
                capacityImpacts.compute(
                    row.schoolId(), row.id(), row.version(), row.capacity(), target);
            items.add(publicImpact(row, impact, details));
          }
          return new RoomCapacityPreview(items);
        });
  }

  @Override
  public RoomBatchResult batch(RoomBatchRequest input) {
    var actor = actors.requireResource("ROOM", true);
    if (input == null
        || input.requestId() == null
        || input.schoolId() == null
        || input.rooms().isEmpty()
        || input.rooms().size() > 500) throw new IllegalArgumentException("需要请求身份、学校和 1–500 间教室");
    if (input.rooms().stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("教室不能为空");
    var roomIds = input.rooms().stream().map(RoomBatchTarget::roomId).toList();
    if (new HashSet<>(roomIds).size() != roomIds.size()) throw new IllegalArgumentException("教室重复");
    if (input.rooms().stream()
        .anyMatch(
            target ->
                target.roomId() == null
                    || target.expectedVersion() == null
                    || target.expectedVersion() < 0))
      throw new IllegalArgumentException("每个教室都需要版本");
    if (input.campusId() == null && input.capacity() == null)
      throw new IllegalArgumentException("请选择要修改的校区或容量");
    if (input.capacity() != null && (input.capacity() <= 0 || input.capacity() > 100000))
      throw new IllegalArgumentException("容量须为正整数");
    if (!actor.schools().contains(input.schoolId())) throw new AccessDeniedException("学校不可访问");
    String fingerprint = fingerprint(input);
    var state =
        tx.execute(
            actor.tenantId(),
            () -> {
              schoolGuard.lock(actor.tenantId());
              var verified = actors.requireResourceInTransaction("ROOM", true);
              if (!verified.schools().contains(input.schoolId()))
                throw new AccessDeniedException("学校不可访问");
              sql.fetch(
                  "select pg_advisory_xact_lock(hashtextextended(?,0))",
                  "room-batch:"
                      + verified.tenantId()
                      + ":"
                      + verified.accountId()
                      + ":"
                      + input.requestId());
              var previous =
                  sql.fetchOne(
                      "select fingerprint,scope_ids,scope_label from organization.room_batch_request"
                          + " where tenant_id=? and actor_id=? and request_id=?",
                      verified.tenantId(),
                      verified.accountId(),
                      input.requestId());
              if (previous != null) {
                if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                  throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
                var ids = uuidList(previous, "scope_ids");
                requireScope(verified, input.schoolId(), ids);
                return new BatchState(
                    ids,
                    previous.get("scope_label", String.class),
                    completedItems(verified.tenantId(), verified.accountId(), input.requestId()));
              }
              var ids = input.rooms().stream().map(RoomBatchTarget::roomId).toList();
              requireScope(verified, input.schoolId(), ids);
              if (input.campusId() != null) {
                requireCampus(input.schoolId(), input.campusId());
                campusResourceAccess.requireTargetInTransaction(
                    "ROOM", input.schoolId(), input.campusId());
              }
              sql.execute(
                  "insert into organization.room_batch_request"
                      + "(tenant_id,actor_id,request_id,fingerprint,school_id,target_campus_id,"
                      + "target_capacity,scope_ids,scope_label) values (?,?,?,?,?,?,?,?::uuid[],?)",
                  verified.tenantId(),
                  verified.accountId(),
                  input.requestId(),
                  fingerprint,
                  input.schoolId(),
                  input.campusId(),
                  input.capacity(),
                  uuidArray(ids),
                  "所选 " + ids.size() + " 间教室");
              return new BatchState(ids, "所选 " + ids.size() + " 间教室", Map.of());
            });
    var items = new ArrayList<RoomBatchItem>();
    for (var target : input.rooms()) {
      var completed = state.completed().get(target.roomId());
      if (completed != null) {
        items.add(completed);
        continue;
      }
      try {
        var result =
            tx.execute(
                actor.tenantId(),
                () -> {
                  schoolGuard.lock(actor.tenantId());
                  var verified = actors.requireResourceInTransaction("ROOM", true);
                  if (!verified.schools().contains(input.schoolId()))
                    throw new AccessDeniedException("学校不可访问");
                  requireScope(verified, input.schoolId(), List.of(target.roomId()));
                  var stored =
                      storedItemInTransaction(
                          verified, input.requestId(), target.roomId(), input.schoolId());
                  if (stored != null) return stored;
                  var currentRow =
                      sql.fetchOne(
                          "select "
                              + resources.columns(Kind.ROOM)
                              + " from organization.room r where r.id=? and r.school_id=? for update",
                          target.roomId(),
                          input.schoolId());
                  if (currentRow == null) throw new AccessDeniedException("教室不可访问");
                  var row = resources.view(Kind.ROOM, currentRow);
                  schoolGuard.requireActive(input.schoolId());
                  if (row.version() != target.expectedVersion())
                    throw new OrganizationConflict("VERSION_CONFLICT");
                  if (input.campusId() != null && !input.campusId().equals(row.campusId())) {
                    requireCampus(input.schoolId(), input.campusId());
                    campusResourceAccess.requireTargetInTransaction(
                        "ROOM", input.schoolId(), input.campusId());
                  }
                  if (RoomCapacityImpactSupport.requiresImpact(row.capacity(), input.capacity())) {
                    var impact =
                        capacityImpacts.compute(
                            row.schoolId(),
                            row.id(),
                            row.version(),
                            row.capacity(),
                            input.capacity());
                    capacityImpacts.requireToken(target.impactToken(), impact);
                  }
                  int updated;
                  if (input.campusId() != null && input.capacity() != null)
                    updated =
                        sql.execute(
                            "update organization.room set campus_id=?,capacity=?,version=version+1"
                                + " where id=? and version=?",
                            input.campusId(),
                            input.capacity(),
                            target.roomId(),
                            target.expectedVersion());
                  else if (input.campusId() != null)
                    updated =
                        sql.execute(
                            "update organization.room set campus_id=?,version=version+1"
                                + " where id=? and version=?",
                            input.campusId(),
                            target.roomId(),
                            target.expectedVersion());
                  else
                    updated =
                        sql.execute(
                            "update organization.room set capacity=?,version=version+1"
                                + " where id=? and version=?",
                            input.capacity(),
                            target.roomId(),
                            target.expectedVersion());
                  if (updated != 1) throw new OrganizationConflict("VERSION_CONFLICT");
                  var afterRow =
                      sql.fetchOne(
                          "select "
                              + resources.columns(Kind.ROOM)
                              + " from organization.room r where r.id=?",
                          target.roomId());
                  if (afterRow == null) throw new IllegalStateException("教室写入后不可读取");
                  var after = resources.view(Kind.ROOM, afterRow);
                  resources.audit(verified, "UPDATE", row, after);
                  if (input.capacity() != null
                      && RoomCapacityImpactSupport.requiresImpact(row.capacity(), input.capacity()))
                    for (var notice : adjustmentNotices)
                      notice.roomCapacityChanged(
                          verified.tenantId(),
                          verified.accountId(),
                          after.schoolId(),
                          after.id(),
                          input.capacity());
                  sql.execute(
                      "insert into organization.room_batch_item"
                          + "(tenant_id,actor_id,request_id,room_id,version,capacity,campus_id)"
                          + " values (?,?,?,?,?,?,?) on conflict do nothing",
                      verified.tenantId(),
                      verified.accountId(),
                      input.requestId(),
                      target.roomId(),
                      after.version(),
                      after.capacity(),
                      after.campusId());
                  return new RoomBatchItem(
                      target.roomId(),
                      true,
                      null,
                      after.version(),
                      after.capacity(),
                      after.campusId());
                });
        items.add(result);
      } catch (OrganizationConflict conflict) {
        RoomBatchItem stored;
        try {
          stored = storedItemAfterReauthorization(actor, input, target.roomId());
        } catch (AccessDeniedException denied) {
          // 越权目标不把 ID、版本或影响写入失败审计；调用方只得到统一拒绝。
          items.add(new RoomBatchItem(target.roomId(), false, "ACCESS_DENIED", null, null, null));
          recordBatchFailure(FailureAudit.Action.ROOM_BATCH, "ACCESS_DENIED", null);
          continue;
        }
        if (stored != null) items.add(stored);
        else {
          items.add(new RoomBatchItem(target.roomId(), false, conflict.code(), null, null, null));
          recordBatchFailure(FailureAudit.Action.ROOM_BATCH, conflict.code(), target.roomId());
        }
      } catch (AccessDeniedException denied) {
        items.add(new RoomBatchItem(target.roomId(), false, "ACCESS_DENIED", null, null, null));
        recordBatchFailure(FailureAudit.Action.ROOM_BATCH, "ACCESS_DENIED", null);
      } catch (IllegalArgumentException invalid) {
        items.add(new RoomBatchItem(target.roomId(), false, "INVALID_INPUT", null, null, null));
        recordBatchFailure(FailureAudit.Action.ROOM_BATCH, "INVALID_INPUT", target.roomId());
      }
    }
    int succeeded = (int) items.stream().filter(RoomBatchItem::ok).count();
    return new RoomBatchResult(
        state.ids().size(), succeeded, items.size() - succeeded, state.label(), items);
  }

  // ---------------------------------------------------------------- 教室生命周期

  @Override
  public RoomLifecyclePreview previewLifecycle(RoomLifecyclePreviewRequest request) {
    if (request == null || request.schoolId() == null)
      throw new IllegalArgumentException("需要学校和教室");
    if (request.roomIds().isEmpty() || request.roomIds().size() > 500)
      throw new IllegalArgumentException("请选择 1–500 间教室");
    if (request.roomIds().stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("教室不能为空");
    if (new HashSet<>(request.roomIds()).size() != request.roomIds().size())
      throw new IllegalArgumentException("教室重复");
    String mode = effectiveMode(request.effectiveMode());
    validateLifecycleTarget(request.active(), mode, request.effectiveFrom(), request.effectiveTo());
    var actor = actors.requireResource("ROOM", true);
    if (!actor.schools().contains(request.schoolId())) throw new AccessDeniedException("学校不可访问");
    var ids = List.copyOf(new HashSet<>(request.roomIds()));
    return tx.execute(
        actor.tenantId(),
        () -> {
          var verified = actors.requireResourceInTransaction("ROOM", true);
          if (!verified.schools().contains(request.schoolId()))
            throw new AccessDeniedException("学校不可访问");
          requireScope(verified, request.schoolId(), ids);
          var rows =
              sql.fetch(
                      "select "
                          + resources.columns(Kind.ROOM)
                          + " from organization.room r where r.school_id=? and r.id in ("
                          + marks(ids.size())
                          + ") order by r.name,r.id",
                      concat(request.schoolId(), ids))
                  .map(row -> resources.view(Kind.ROOM, row));
          if (rows.size() != ids.size()) throw new AccessDeniedException("教室不可访问");
          boolean details = canReadTeaching(request.schoolId());
          var items = new ArrayList<RoomLifecycleImpact>();
          for (var row : rows) {
            var target =
                targetFacts(
                    row, request.active(), mode, request.effectiveFrom(), request.effectiveTo());
            var impact =
                lifecycleImpacts.compute(
                    row.schoolId(),
                    row.id(),
                    row.version(),
                    Boolean.TRUE.equals(row.active()),
                    row.effectiveFrom(),
                    row.effectiveTo(),
                    target.active(),
                    target.effectiveFrom(),
                    target.effectiveTo());
            items.add(publicLifecycleImpact(row, impact, details));
          }
          return new RoomLifecyclePreview(items);
        });
  }

  @Override
  public RoomLifecycleResult batchLifecycle(RoomLifecycleRequest input) {
    var actor = actors.requireResource("ROOM", true);
    if (input == null
        || input.requestId() == null
        || input.schoolId() == null
        || input.rooms().isEmpty()
        || input.rooms().size() > 500) throw new IllegalArgumentException("需要请求身份、学校和 1–500 间教室");
    if (input.rooms().stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("教室不能为空");
    var roomIds = input.rooms().stream().map(RoomLifecycleTarget::roomId).toList();
    if (new HashSet<>(roomIds).size() != roomIds.size()) throw new IllegalArgumentException("教室重复");
    if (input.rooms().stream()
        .anyMatch(
            target ->
                target.roomId() == null
                    || target.expectedVersion() == null
                    || target.expectedVersion() < 0))
      throw new IllegalArgumentException("每个教室都需要版本");
    String mode = effectiveMode(input.effectiveMode());
    validateLifecycleTarget(input.active(), mode, input.effectiveFrom(), input.effectiveTo());
    if (!actor.schools().contains(input.schoolId())) throw new AccessDeniedException("学校不可访问");
    String fingerprint = lifecycleFingerprint(input, mode);
    var state =
        tx.execute(
            actor.tenantId(),
            () -> {
              schoolGuard.lock(actor.tenantId());
              var verified = actors.requireResourceInTransaction("ROOM", true);
              if (!verified.schools().contains(input.schoolId()))
                throw new AccessDeniedException("学校不可访问");
              sql.fetch(
                  "select pg_advisory_xact_lock(hashtextextended(?,0))",
                  "room-lifecycle:"
                      + verified.tenantId()
                      + ":"
                      + verified.accountId()
                      + ":"
                      + input.requestId());
              var previous =
                  sql.fetchOne(
                      "select fingerprint,scope_ids,scope_label from organization.room_lifecycle_request"
                          + " where tenant_id=? and actor_id=? and request_id=?",
                      verified.tenantId(),
                      verified.accountId(),
                      input.requestId());
              if (previous != null) {
                if (!fingerprint.equals(previous.get("fingerprint", String.class)))
                  throw new OrganizationConflict("IDEMPOTENCY_MISMATCH");
                var ids = uuidList(previous, "scope_ids");
                requireScope(verified, input.schoolId(), ids);
                return new LifecycleBatchState(
                    ids,
                    previous.get("scope_label", String.class),
                    completedLifecycleItems(
                        verified.tenantId(), verified.accountId(), input.requestId()));
              }
              var ids = input.rooms().stream().map(RoomLifecycleTarget::roomId).toList();
              requireScope(verified, input.schoolId(), ids);
              sql.execute(
                  "insert into organization.room_lifecycle_request"
                      + "(tenant_id,actor_id,request_id,fingerprint,school_id,target_active,"
                      + "target_effective_mode,target_effective_from,target_effective_to,"
                      + "scope_ids,scope_label) values (?,?,?,?,?,?,?,?,?,?::uuid[],?)",
                  verified.tenantId(),
                  verified.accountId(),
                  input.requestId(),
                  fingerprint,
                  input.schoolId(),
                  input.active(),
                  mode,
                  "PERIOD".equals(mode) ? input.effectiveFrom() : null,
                  "PERIOD".equals(mode) ? input.effectiveTo() : null,
                  uuidArray(ids),
                  "所选 " + ids.size() + " 间教室");
              return new LifecycleBatchState(
                  ids, "所选 " + ids.size() + " 间教室", Map.<UUID, RoomLifecycleItem>of());
            });
    var items = new ArrayList<RoomLifecycleItem>();
    for (var target : input.rooms()) {
      var completed = state.completed().get(target.roomId());
      if (completed != null) {
        items.add(completed);
        continue;
      }
      try {
        var result =
            tx.execute(
                actor.tenantId(),
                () -> {
                  schoolGuard.lock(actor.tenantId());
                  var verified = actors.requireResourceInTransaction("ROOM", true);
                  if (!verified.schools().contains(input.schoolId()))
                    throw new AccessDeniedException("学校不可访问");
                  requireScope(verified, input.schoolId(), List.of(target.roomId()));
                  var stored =
                      storedLifecycleItemInTransaction(
                          verified, input.requestId(), target.roomId(), input.schoolId());
                  if (stored != null) return stored;
                  var currentRow =
                      sql.fetchOne(
                          "select "
                              + resources.columns(Kind.ROOM)
                              + " from organization.room r where r.id=? and r.school_id=? for update",
                          target.roomId(),
                          input.schoolId());
                  if (currentRow == null) throw new AccessDeniedException("教室不可访问");
                  var row = resources.view(Kind.ROOM, currentRow);
                  schoolGuard.requireActive(input.schoolId());
                  if (row.version() != target.expectedVersion())
                    throw new OrganizationConflict("VERSION_CONFLICT");
                  var facts =
                      targetFacts(
                          row, input.active(), mode, input.effectiveFrom(), input.effectiveTo());
                  var impact =
                      lifecycleImpacts.compute(
                          row.schoolId(),
                          row.id(),
                          row.version(),
                          Boolean.TRUE.equals(row.active()),
                          row.effectiveFrom(),
                          row.effectiveTo(),
                          facts.active(),
                          facts.effectiveFrom(),
                          facts.effectiveTo());
                  lifecycleImpacts.requireToken(target.impactToken(), impact);
                  if (impact.changed()) {
                    int updated =
                        sql.execute(
                            "update organization.room set active=?,effective_from=?,effective_to=?,"
                                + "version=version+1 where id=? and version=?",
                            facts.active(),
                            facts.effectiveFrom(),
                            facts.effectiveTo(),
                            target.roomId(),
                            target.expectedVersion());
                    if (updated != 1) throw new OrganizationConflict("VERSION_CONFLICT");
                  }
                  var afterRow =
                      sql.fetchOne(
                          "select "
                              + resources.columns(Kind.ROOM)
                              + " from organization.room r where r.id=?",
                          target.roomId());
                  if (afterRow == null) throw new IllegalStateException("教室写入后不可读取");
                  var after = resources.view(Kind.ROOM, afterRow);
                  if (impact.changed()) resources.audit(verified, "UPDATE", row, after);
                  if (impact.changed() && !facts.active()) {
                    notifyLifecycle(
                        verified, after, facts, RoomAdjustmentNotice.ROOM_INACTIVE, impact.total());
                  } else if (impact.changed() && impact.total() > 0) {
                    notifyLifecycle(
                        verified,
                        after,
                        facts,
                        RoomAdjustmentNotice.ROOM_OUTSIDE_EFFECTIVE_PERIOD,
                        impact.total());
                  }
                  sql.execute(
                      "insert into organization.room_lifecycle_item"
                          + "(tenant_id,actor_id,request_id,room_id,version,active,effective_from,effective_to)"
                          + " values (?,?,?,?,?,?,?,?) on conflict do nothing",
                      verified.tenantId(),
                      verified.accountId(),
                      input.requestId(),
                      target.roomId(),
                      after.version(),
                      after.active(),
                      after.effectiveFrom(),
                      after.effectiveTo());
                  return new RoomLifecycleItem(
                      target.roomId(),
                      true,
                      null,
                      after.version(),
                      after.active(),
                      after.effectiveFrom(),
                      after.effectiveTo());
                });
        items.add(result);
      } catch (OrganizationConflict conflict) {
        RoomLifecycleItem stored;
        try {
          stored = storedLifecycleItemAfterReauthorization(actor, input, target.roomId());
        } catch (AccessDeniedException denied) {
          items.add(
              new RoomLifecycleItem(
                  target.roomId(), false, "ACCESS_DENIED", null, null, null, null));
          recordBatchFailure(FailureAudit.Action.ROOM_LIFECYCLE, "ACCESS_DENIED", null);
          continue;
        }
        if (stored != null) items.add(stored);
        else {
          items.add(
              new RoomLifecycleItem(
                  target.roomId(), false, conflict.code(), null, null, null, null));
          recordBatchFailure(FailureAudit.Action.ROOM_LIFECYCLE, conflict.code(), target.roomId());
        }
      } catch (AccessDeniedException denied) {
        items.add(
            new RoomLifecycleItem(target.roomId(), false, "ACCESS_DENIED", null, null, null, null));
        recordBatchFailure(FailureAudit.Action.ROOM_LIFECYCLE, "ACCESS_DENIED", null);
      } catch (IllegalArgumentException invalid) {
        items.add(
            new RoomLifecycleItem(target.roomId(), false, "INVALID_INPUT", null, null, null, null));
        recordBatchFailure(FailureAudit.Action.ROOM_LIFECYCLE, "INVALID_INPUT", target.roomId());
      }
    }
    int succeeded = (int) items.stream().filter(RoomLifecycleItem::ok).count();
    return new RoomLifecycleResult(
        state.ids().size(), succeeded, items.size() - succeeded, state.label(), items);
  }

  private record LifecycleBatchState(
      List<UUID> ids, String label, Map<UUID, RoomLifecycleItem> completed) {}

  private record TargetFacts(boolean active, LocalDate effectiveFrom, LocalDate effectiveTo) {}

  private static String effectiveMode(String raw) {
    if (raw == null || raw.isBlank()) return "KEEP";
    String mode = raw.strip().toUpperCase(Locale.ROOT);
    if (!Set.of("KEEP", "PERMANENT", "PERIOD").contains(mode))
      throw new IllegalArgumentException("有效期模式无效");
    return mode;
  }

  private static void validateLifecycleTarget(
      Boolean active, String mode, LocalDate from, LocalDate to) {
    if (active == null && "KEEP".equals(mode))
      throw new IllegalArgumentException("请选择要修改的启停状态或有效期");
    if ("KEEP".equals(mode) && (from != null || to != null))
      throw new IllegalArgumentException("保持不变时不能提交有效期");
    if ("PERMANENT".equals(mode) && (from != null || to != null))
      throw new IllegalArgumentException("长期有效不能提交起止日期");
    if ("PERIOD".equals(mode)) {
      if (from == null || to == null) throw new IllegalArgumentException("指定有效期需要起止日期");
      if (from.isAfter(to)) throw new IllegalArgumentException("有效期开始不能晚于结束");
    }
    if (from != null && to != null && from.isAfter(to))
      throw new IllegalArgumentException("有效期开始不能晚于结束");
  }

  private static TargetFacts targetFacts(
      ResourceView row, Boolean active, String mode, LocalDate from, LocalDate to) {
    boolean targetActive = active == null ? Boolean.TRUE.equals(row.active()) : active;
    if ("KEEP".equals(mode))
      return new TargetFacts(targetActive, row.effectiveFrom(), row.effectiveTo());
    if ("PERMANENT".equals(mode)) return new TargetFacts(targetActive, null, null);
    return new TargetFacts(targetActive, from, to);
  }

  private RoomLifecycleImpact publicLifecycleImpact(
      ResourceView row, RoomLifecycleImpactSupport.Impact impact, boolean details) {
    var lessons = new ArrayList<RoomCapacityLesson>();
    if (details)
      for (var lesson : impact.lessons())
        lessons.add(
            new RoomCapacityLesson(
                lesson.lessonId(),
                lesson.classId(),
                lesson.className(),
                lesson.lessonDate(),
                lesson.startsAt(),
                lesson.endsAt(),
                lesson.status(),
                lesson.memberCount(),
                lesson.version()));
    Long affected = details ? impact.total() : null;
    return new RoomLifecycleImpact(
        row.id(),
        row.name(),
        row.campusId(),
        row.campusName(),
        row.version(),
        Boolean.TRUE.equals(row.active()),
        row.effectiveFrom(),
        row.effectiveTo(),
        impact.targetActive(),
        impact.targetEffectiveFrom(),
        impact.targetEffectiveTo(),
        affected,
        details && impact.truncated(),
        details,
        lessons,
        impact.token());
  }

  private void notifyLifecycle(
      Actor actor, ResourceView room, TargetFacts facts, String reason, long affected) {
    if (affected <= 0) return;
    for (var notice : adjustmentNotices)
      notice.roomLifecycleChanged(
          actor.tenantId(),
          actor.accountId(),
          room.schoolId(),
          room.id(),
          facts.active(),
          facts.effectiveFrom(),
          facts.effectiveTo(),
          reason);
  }

  private Map<UUID, RoomLifecycleItem> completedLifecycleItems(
      UUID tenantId, UUID actorId, UUID requestId) {
    var result = new LinkedHashMap<UUID, RoomLifecycleItem>();
    sql.fetch(
            "select room_id,version,active,effective_from,effective_to"
                + " from organization.room_lifecycle_item"
                + " where tenant_id=? and actor_id=? and request_id=?",
            tenantId,
            actorId,
            requestId)
        .forEach(
            row -> {
              UUID roomId = row.get("room_id", UUID.class);
              result.put(
                  roomId,
                  new RoomLifecycleItem(
                      roomId,
                      true,
                      null,
                      row.get("version", Long.class),
                      row.get("active", Boolean.class),
                      row.get("effective_from", LocalDate.class),
                      row.get("effective_to", LocalDate.class)));
            });
    return result;
  }

  private RoomLifecycleItem storedLifecycleItemInTransaction(
      Actor current, UUID requestId, UUID roomId, UUID schoolId) {
    var row =
        sql.fetchOne(
            "select version,active,effective_from,effective_to"
                + " from organization.room_lifecycle_item"
                + " where tenant_id=? and actor_id=? and request_id=? and room_id=?",
            current.tenantId(),
            current.accountId(),
            requestId,
            roomId);
    if (row == null) return null;
    if (sql.fetchOne("select 1 from organization.room where id=? and school_id=?", roomId, schoolId)
        == null) throw new AccessDeniedException("教室不可访问");
    return new RoomLifecycleItem(
        roomId,
        true,
        null,
        row.get("version", Long.class),
        row.get("active", Boolean.class),
        row.get("effective_from", LocalDate.class),
        row.get("effective_to", LocalDate.class));
  }

  private RoomLifecycleItem storedLifecycleItemAfterReauthorization(
      Actor actor, RoomLifecycleRequest input, UUID roomId) {
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("ROOM", true);
          if (!current.schools().contains(input.schoolId()))
            throw new AccessDeniedException("学校不可访问");
          return storedLifecycleItemInTransaction(
              current, input.requestId(), roomId, input.schoolId());
        });
  }

  private static String lifecycleFingerprint(RoomLifecycleRequest input, String mode) {
    var rooms =
        input.rooms().stream()
            .sorted(java.util.Comparator.comparing(RoomLifecycleTarget::roomId))
            .toList();
    StringBuilder canonical =
        new StringBuilder()
            .append("school=")
            .append(input.schoolId())
            .append("\nactive=")
            .append(Objects.toString(input.active(), ""))
            .append("\nmode=")
            .append(mode)
            .append("\nfrom=")
            .append(Objects.toString(input.effectiveFrom(), ""))
            .append("\nto=")
            .append(Objects.toString(input.effectiveTo(), ""));
    for (var room : rooms)
      canonical
          .append("\nroom=")
          .append(room.roomId())
          .append(':')
          .append(room.expectedVersion())
          .append(':')
          .append(Objects.toString(room.impactToken(), ""));
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  private RoomCapacityImpact publicImpact(
      ResourceView row, RoomCapacityImpactSupport.Impact impact, boolean details) {
    var lessons = new ArrayList<RoomCapacityLesson>();
    if (details)
      for (RoomCapacityProjection.FutureLesson lesson : impact.lessons())
        lessons.add(
            new RoomCapacityLesson(
                lesson.lessonId(),
                lesson.classId(),
                lesson.className(),
                lesson.lessonDate(),
                lesson.startsAt(),
                lesson.endsAt(),
                lesson.status(),
                lesson.memberCount(),
                lesson.version()));
    // 没有教务读取范围时不返回准确总数、截断暗示或明细；令牌仍由完整摘要计算，供执行时复核。
    Long affected = details ? impact.total() : null;
    return new RoomCapacityImpact(
        row.id(),
        row.name(),
        row.campusId(),
        row.campusName(),
        row.version(),
        impact.currentCapacity(),
        impact.targetCapacity(),
        affected,
        details && impact.truncated(),
        details,
        lessons,
        impact.token());
  }

  private boolean canReadTeaching(UUID schoolId) {
    try {
      return actors.requireResourceInTransaction("TEACHING", false).schools().contains(schoolId);
    } catch (AccessDeniedException denied) {
      return false;
    }
  }

  private void requireCampus(UUID schoolId, UUID campusId) {
    var row =
        sql.fetchOne(
            "select active from organization.unit where id=? and school_id=? and kind='CAMPUS'",
            campusId,
            schoolId);
    if (row == null) throw new AccessDeniedException("校区不可访问");
    if (!Boolean.TRUE.equals(row.get("active", Boolean.class)))
      throw new OrganizationConflict("CAMPUS_INACTIVE");
  }

  /** 逐项失败复用现有失败审计；与成功项的业务事务分开，越权项不带对象细节。 */
  private void recordBatchFailure(FailureAudit.Action action, String code, UUID resource) {
    AuditSubject subject = null;
    try {
      subject = actors.auditSubject().orElse(null);
    } catch (RuntimeException unavailable) {
      /* 身份库故障时只记未知主体，不凭输入补全。 */
    }
    var trace = RequestTrace.id();
    failures.append(
        new FailureAudit.Entry(
            UUID.randomUUID(),
            trace == null ? UUID.randomUUID() : trace,
            subject == null ? null : subject.tenantId(),
            subject == null ? null : subject.accountId(),
            action,
            RequestTrace.source() == null ? RequestTrace.Source.APPLICATION : RequestTrace.source(),
            FailureAudit.Result.REJECTED,
            code,
            resource));
  }

  private void requireScope(Actor actor, UUID schoolId, List<UUID> ids) {
    if (ids.isEmpty()) throw new AccessDeniedException("教室不可访问");
    var read = campusResourceAccess.filter(actor, "ROOM", "READ", "r.campus_id", "r.school_id");
    var maintain =
        campusResourceAccess.filter(actor, "ROOM", "MAINTAIN", "r.campus_id", "r.school_id");
    var args = new ArrayList<Object>();
    args.add(schoolId);
    args.addAll(ids);
    args.addAll(read.args());
    args.addAll(maintain.args());
    var rows =
        sql.fetch(
            "select r.id from organization.room r where r.school_id=? and r.id in ("
                + marks(ids.size())
                + ")"
                + read.sql()
                + maintain.sql(),
            args.toArray());
    if (rows.size() != ids.size() || !actor.schools().contains(schoolId))
      throw new AccessDeniedException("教室不可访问");
  }

  private Map<UUID, RoomBatchItem> completedItems(UUID tenantId, UUID actorId, UUID requestId) {
    var result = new LinkedHashMap<UUID, RoomBatchItem>();
    sql.fetch(
            "select room_id,version,capacity,campus_id from organization.room_batch_item"
                + " where tenant_id=? and actor_id=? and request_id=?",
            tenantId,
            actorId,
            requestId)
        .forEach(
            row -> {
              UUID roomId = row.get("room_id", UUID.class);
              result.put(
                  roomId,
                  new RoomBatchItem(
                      roomId,
                      true,
                      null,
                      row.get("version", Long.class),
                      row.get("capacity", Integer.class),
                      row.get("campus_id", UUID.class)));
            });
    return result;
  }

  private RoomBatchItem storedItemInTransaction(
      Actor current, UUID requestId, UUID roomId, UUID schoolId) {
    var row =
        sql.fetchOne(
            "select version,capacity,campus_id from organization.room_batch_item"
                + " where tenant_id=? and actor_id=? and request_id=? and room_id=?",
            current.tenantId(),
            current.accountId(),
            requestId,
            roomId);
    if (row == null) return null;
    if (sql.fetchOne("select 1 from organization.room where id=? and school_id=?", roomId, schoolId)
        == null) throw new AccessDeniedException("教室不可访问");
    return new RoomBatchItem(
        roomId,
        true,
        null,
        row.get("version", Long.class),
        row.get("capacity", Integer.class),
        row.get("campus_id", UUID.class));
  }

  private RoomBatchItem storedItemAfterReauthorization(
      Actor actor, RoomBatchRequest input, UUID roomId) {
    return tx.execute(
        actor.tenantId(),
        () -> {
          schoolGuard.lock(actor.tenantId());
          var current = actors.requireResourceInTransaction("ROOM", true);
          if (!current.schools().contains(input.schoolId()))
            throw new AccessDeniedException("学校不可访问");
          return storedItemInTransaction(current, input.requestId(), roomId, input.schoolId());
        });
  }

  private static String fingerprint(RoomBatchRequest input) {
    var rooms =
        input.rooms().stream()
            .sorted(java.util.Comparator.comparing(RoomBatchTarget::roomId))
            .toList();
    StringBuilder canonical =
        new StringBuilder()
            .append("school=")
            .append(input.schoolId())
            .append("\ncampus=")
            .append(Objects.toString(input.campusId(), ""))
            .append("\ncapacity=")
            .append(Objects.toString(input.capacity(), ""));
    for (var room : rooms)
      canonical
          .append("\nroom=")
          .append(room.roomId())
          .append(':')
          .append(room.expectedVersion())
          .append(':')
          .append(Objects.toString(room.impactToken(), ""));
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
    }
  }

  private static String like(String raw) {
    String value = raw == null ? "" : raw.strip();
    if (value.length() > 100) throw new IllegalArgumentException("检索条件过长");
    return "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  private static String marks(int count) {
    return String.join(",", java.util.Collections.nCopies(count, "?"));
  }

  private static Object[] concat(UUID schoolId, List<UUID> ids) {
    var args = new ArrayList<Object>();
    args.add(schoolId);
    args.addAll(ids);
    return args.toArray();
  }

  private static String uuidArray(List<UUID> ids) {
    return ids.stream()
        .map(UUID::toString)
        .collect(java.util.stream.Collectors.joining(",", "{", "}"));
  }

  private static List<UUID> uuidList(org.jooq.Record row, String column) {
    Object value = row.get(column);
    if (value instanceof UUID[] array) return List.of(array);
    if (value instanceof java.sql.Array array) {
      try {
        Object raw = array.getArray();
        if (raw instanceof UUID[] ids) return List.of(ids);
      } catch (java.sql.SQLException error) {
        throw new IllegalStateException("无法读取批量请求范围", error);
      }
    }
    String text = Objects.toString(value, "").strip();
    if (text.startsWith("{") && text.endsWith("}")) {
      text = text.substring(1, text.length() - 1);
      if (text.isBlank()) return List.of();
      return java.util.Arrays.stream(text.split(",")).map(UUID::fromString).toList();
    }
    throw new IllegalStateException("批量请求范围格式无效");
  }

  private record BatchState(List<UUID> ids, String label, Map<UUID, RoomBatchItem> completed) {}
}
