package org.teraschool.admissions.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.admissions.api.Campaign;
import org.teraschool.admissions.api.CampaignCommands;
import org.teraschool.admissions.api.CampaignConflict;
import org.teraschool.admissions.api.CampaignQueries;
import org.teraschool.admissions.api.CampaignSummary;
import org.teraschool.identity.api.Actor;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.organization.api.SchoolAccess;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;

/**
 * 市场活动与活动成本核算。
 *
 * <p>活动只维护预算与实际两列成本，不做费用分摊；转化与单客成本按客户归属实时统计， 因此调整客户归属后无需重算或回填活动汇总。写入带请求幂等与版本校验，冲突码与客户域一致。
 */
@Service
class CampaignService implements CampaignQueries, CampaignCommands {
  /** 活动日期按学校本地日历日解释。 */
  private static final ZoneId LOCAL_ZONE = ZoneId.of("Asia/Shanghai");

  private static final Set<String> STATUSES = Set.of("PLANNED", "ACTIVE", "CLOSED");

  private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999.99");

  private static final int MAX_PARTICIPANTS = 1_000_000;

  private static final String SELECT =
      "select campaign.id,campaign.school_id,campaign.name,campaign.channel_id,"
          + "channel_entity.name as channel_name,campaign.start_date,campaign.end_date,"
          + "campaign.status,campaign.budget_amount,campaign.actual_amount,"
          + "campaign.participant_count,campaign.owner_id,"
          + "owner_employee.name as owner_name,campaign.note,campaign.version,"
          + "campaign.created_at,campaign.updated_at"
          + " from admissions.marketing_campaign campaign"
          + " left join admissions.channel channel_entity on channel_entity.tenant_id=campaign.tenant_id"
          + " and channel_entity.id=campaign.channel_id"
          + " left join organization.employee owner_employee on owner_employee.tenant_id=campaign.tenant_id"
          + " and owner_employee.school_id=campaign.school_id"
          + " and owner_employee.account_id=campaign.owner_id";

  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final DSLContext sql;
  private final SchoolAccess schools;

  CampaignService(
      CurrentActor actors, TenantTransactions tx, DSLContext sql, SchoolAccess schools) {
    this.actors = actors;
    this.tx = tx;
    this.sql = sql;
    this.schools = schools;
  }

  @Override
  public List<Campaign> list(UUID schoolId, String status) {
    if (schoolId == null) throw new IllegalArgumentException("学校无效");
    var statusFilter = status(status);
    var action = actors.requireAction("CAMPAIGN_READ");
    if (!action.schools().contains(schoolId)) throw new AccessDeniedException("无该学校市场活动查看权限");
    return tx.execute(
        action.tenantId(),
        () -> {
          schools.lockTenant(action.tenantId());
          var verified = actors.requireActionInTransaction("CAMPAIGN_READ");
          if (!verified.schools().contains(schoolId))
            throw new AccessDeniedException("无该学校市场活动查看权限");
          var query = new StringBuilder(SELECT);
          query.append(" where campaign.tenant_id=? and campaign.school_id=?");
          var bindings = new ArrayList<Object>();
          bindings.add(action.tenantId());
          bindings.add(schoolId);
          if (statusFilter != null) {
            query.append(" and campaign.status=?");
            bindings.add(statusFilter);
          }
          query.append(" order by campaign.start_date desc,campaign.id");
          return sql.fetch(query.toString(), bindings.toArray()).stream().map(this::view).toList();
        });
  }

  @Override
  public CampaignSummary summary(UUID campaignId) {
    if (campaignId == null) throw new IllegalArgumentException("活动无效");
    var action = actors.requireAction("CAMPAIGN_READ");
    return tx.execute(
        action.tenantId(),
        () -> {
          schools.lockTenant(action.tenantId());
          var verified = actors.requireActionInTransaction("CAMPAIGN_READ");
          var campaign = requireReadable(verified, campaignId);
          var row =
              sql.fetchOne(
                  "select count(distinct c.id) as registered,"
                      + "count(distinct c.id) filter (where c.effective_consult_at is not null)"
                      + " as effective_consult,"
                      + "count(distinct link.customer_id) as converted"
                      + " from admissions.customer c"
                      + " left join admissions.customer_student_link link"
                      + " on link.tenant_id=c.tenant_id and link.customer_id=c.id"
                      + " where c.tenant_id=? and c.campaign_id=? and c.merged_into_id is null",
                  action.tenantId(),
                  campaignId);
          long registered = row == null ? 0 : longValue(row, "registered");
          long effectiveConsult = row == null ? 0 : longValue(row, "effective_consult");
          long converted = row == null ? 0 : longValue(row, "converted");
          var actual = campaign.get("actual_amount", BigDecimal.class);
          return new CampaignSummary(
              campaignId,
              campaign.get("name", String.class),
              campaign.get("status", String.class),
              registered,
              effectiveConsult,
              converted,
              conversionRate(converted, registered),
              campaign.get("budget_amount", BigDecimal.class),
              actual,
              costPerCustomer(actual, registered));
        });
  }

  @Override
  public Campaign create(CampaignCreate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (command == null || command.requestId() == null || command.schoolId() == null)
        throw new IllegalArgumentException("需要请求身份和学校");
      var name = name(command.name());
      if (command.startDate() == null || command.endDate() == null)
        throw new IllegalArgumentException("需要活动开始与结束日期");
      if (command.endDate().isBefore(command.startDate()))
        throw new IllegalArgumentException("活动结束日期不能早于开始日期");
      var budget = amount(command.budgetAmount(), "活动预算");
      var note = note(command.note());
      var action = actors.requireAction("CAMPAIGN_MAINTAIN");
      var tenantId = action.tenantId();
      var accountId = action.accountId();
      var ownerId = command.ownerId() == null ? accountId : command.ownerId();
      var fingerprint =
          CustomerService.fingerprint(
              tenantId.toString(),
              accountId.toString(),
              "CREATE",
              command.schoolId().toString(),
              name,
              Objects.toString(command.channelId(), ""),
              command.startDate().toString(),
              command.endDate().toString(),
              budget.toPlainString(),
              ownerId.toString(),
              Objects.toString(note, ""));
      return tx.execute(
          tenantId,
          () -> {
            schools.lockTenant(tenantId);
            var verified = actors.requireActionInTransaction("CAMPAIGN_MAINTAIN");
            if (!verified.schools().contains(command.schoolId())
                || !schools.require(command.schoolId()).active())
              throw new AccessDeniedException("无该学校市场活动维护权限或学校已停用");
            var prior =
                sql.fetchOne(
                    "select campaign_id,fingerprint from admissions.campaign_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    tenantId,
                    accountId,
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new CampaignConflict("IDEMPOTENCY_MISMATCH");
              return view(requireReadable(verified, prior.get("campaign_id", UUID.class)));
            }
            requireChannel(command.schoolId(), command.channelId());
            requireOwner(command.schoolId(), ownerId);
            requireUniqueName(tenantId, command.schoolId(), name, null);
            var id = UUID.randomUUID();
            sql.execute(
                "insert into admissions.marketing_campaign(id,tenant_id,school_id,name,channel_id,"
                    + "start_date,end_date,status,budget_amount,actual_amount,participant_count,"
                    + "owner_id,note) values (?,?,?,?,?,?,?,'PLANNED',?,0,0,?,?)",
                id,
                tenantId,
                command.schoolId(),
                name,
                command.channelId(),
                command.startDate(),
                command.endDate(),
                budget,
                ownerId,
                note);
            sql.execute(
                "insert into admissions.campaign_request(id,tenant_id,actor_id,request_id,school_id,"
                    + "campaign_id,kind,fingerprint) values (?,?,?,?,?,?,'CREATE',?)",
                UUID.randomUUID(),
                tenantId,
                accountId,
                command.requestId(),
                command.schoolId(),
                id,
                fingerprint);
            audit(
                tenantId,
                accountId,
                command.schoolId(),
                id,
                command.requestId(),
                "CAMPAIGN_CREATED",
                "name=" + name);
            return view(requireReadable(verified, id));
          });
    }
  }

  @Override
  public Campaign update(UUID id, CampaignUpdate command) {
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      if (id == null || command == null || command.requestId() == null)
        throw new IllegalArgumentException("需要活动、请求身份和版本");
      if (command.expectedVersion() < 0) throw new IllegalArgumentException("活动版本无效");
      var actual = amount(command.actualAmount(), "活动实际成本");
      var status = status(command.status());
      var participants = participantCount(command.participantCount());
      var note = note(command.note());
      var updatedName = command.name() == null ? null : name(command.name());
      var action = actors.requireAction("CAMPAIGN_MAINTAIN");
      var tenantId = action.tenantId();
      var accountId = action.accountId();
      var fingerprint =
          CustomerService.fingerprint(
              tenantId.toString(),
              accountId.toString(),
              "UPDATE",
              id.toString(),
              Long.toString(command.expectedVersion()),
              Objects.toString(actual, ""),
              Objects.toString(status, ""),
              Objects.toString(participants, ""),
              Objects.toString(note, ""),
              Objects.toString(updatedName, ""));
      return tx.execute(
          tenantId,
          () -> {
            schools.lockTenant(tenantId);
            var verified = actors.requireActionInTransaction("CAMPAIGN_MAINTAIN");
            sql.execute(
                "select pg_advisory_xact_lock(hashtextextended(?,0))",
                accountId + ":" + command.requestId());
            var prior =
                sql.fetchOne(
                    "select campaign_id,fingerprint from admissions.campaign_request"
                        + " where tenant_id=? and actor_id=? and request_id=?",
                    tenantId,
                    accountId,
                    command.requestId());
            if (prior != null) {
              if (!fingerprint.equals(prior.get("fingerprint", String.class)))
                throw new CampaignConflict("IDEMPOTENCY_MISMATCH");
              var replay = requireReadable(verified, prior.get("campaign_id", UUID.class));
              if (!replay.get("id", UUID.class).equals(id))
                throw new CampaignConflict("IDEMPOTENCY_MISMATCH");
              return view(replay);
            }
            var row =
                sql.fetchOne(
                    "select id,school_id,actual_amount,status,participant_count,note,name,version"
                        + " from admissions.marketing_campaign where id=? for update",
                    id);
            if (row == null) throw new AccessDeniedException("活动不存在或不可访问");
            var schoolId = row.get("school_id", UUID.class);
            if (!verified.schools().contains(schoolId) || !schools.require(schoolId).active())
              throw new AccessDeniedException("无该学校市场活动维护权限或学校已停用");
            if (row.get("version", Long.class) != command.expectedVersion())
              throw new CampaignConflict("VERSION_CONFLICT");
            var newActual = actual == null ? row.get("actual_amount", BigDecimal.class) : actual;
            var newStatus = status == null ? row.get("status", String.class) : status;
            var newParticipants =
                participants == null ? row.get("participant_count", Integer.class) : participants;
            var newNote = note == null ? row.get("note", String.class) : note;
            var newName = updatedName == null ? row.get("name", String.class) : updatedName;
            var changed = new ArrayList<String>();
            if (newActual.compareTo(row.get("actual_amount", BigDecimal.class)) != 0)
              changed.add("actual_amount");
            if (!newStatus.equals(row.get("status", String.class))) changed.add("status");
            if (!newParticipants.equals(row.get("participant_count", Integer.class)))
              changed.add("participant_count");
            if (!Objects.equals(newNote, row.get("note", String.class))) changed.add("note");
            if (!newName.equals(row.get("name", String.class))) {
              requireUniqueName(tenantId, schoolId, newName, id);
              changed.add("name");
            }
            if (!changed.isEmpty()) {
              if (sql.execute(
                      "update admissions.marketing_campaign set actual_amount=?,status=?,"
                          + "participant_count=?,note=?,name=?,updated_at=CURRENT_TIMESTAMP,"
                          + "version=version+1 where id=? and version=?",
                      newActual,
                      newStatus,
                      newParticipants,
                      newNote,
                      newName,
                      id,
                      command.expectedVersion())
                  != 1) throw new CampaignConflict("VERSION_CONFLICT");
            }
            sql.execute(
                "insert into admissions.campaign_request(id,tenant_id,actor_id,request_id,school_id,"
                    + "campaign_id,kind,fingerprint) values (?,?,?,?,?,?,'UPDATE',?)",
                UUID.randomUUID(),
                tenantId,
                accountId,
                command.requestId(),
                schoolId,
                id,
                fingerprint);
            audit(
                tenantId,
                accountId,
                schoolId,
                id,
                command.requestId(),
                "CAMPAIGN_UPDATED",
                changed.isEmpty() ? "无字段变化" : String.join(",", changed));
            return view(requireReadable(verified, id));
          });
    }
  }

  private Record requireReadable(Actor actor, UUID id) {
    var row = sql.fetchOne(SELECT + " where campaign.id=?", id);
    if (row == null || !actor.schools().contains(row.get("school_id", UUID.class)))
      throw new AccessDeniedException("活动不存在或不可访问");
    return row;
  }

  private void requireChannel(UUID schoolId, UUID channelId) {
    if (channelId == null) return;
    if (!sql.fetchExists(
        sql.selectOne()
            .from("admissions.channel")
            .where("id=? and school_id=? and active", channelId, schoolId)))
      throw new CampaignConflict("CHANNEL_UNAVAILABLE");
  }

  /** 同校活动名称唯一；并发下由唯一约束兜底。 */
  private void requireUniqueName(UUID tenantId, UUID schoolId, String name, UUID excludeId) {
    var query =
        new StringBuilder(
            "select 1 from admissions.marketing_campaign"
                + " where tenant_id=? and school_id=? and name=?");
    var bindings = new ArrayList<Object>();
    bindings.add(tenantId);
    bindings.add(schoolId);
    bindings.add(name);
    if (excludeId != null) {
      query.append(" and id<>?");
      bindings.add(excludeId);
    }
    if (sql.fetchOne(query.toString(), bindings.toArray()) != null)
      throw new CampaignConflict("CAMPAIGN_NAME_CONFLICT");
  }

  private void requireOwner(UUID schoolId, UUID ownerId) {
    if (sql.fetchExists(
        sql.selectOne()
            .from("organization.employee employee")
            .join("identity.account account")
            .on("account.tenant_id=employee.tenant_id and account.id=employee.account_id")
            .where(
                "employee.school_id=? and employee.account_id=? and account.active",
                schoolId,
                ownerId))) return;
    throw new CampaignConflict("OWNER_UNAVAILABLE");
  }

  private void audit(
      UUID tenantId,
      UUID actorId,
      UUID schoolId,
      UUID campaignId,
      UUID requestId,
      String action,
      String detail) {
    sql.execute(
        "insert into audit.customer_event(tenant_id,actor_id,actor_type,school_id,customer_id,"
            + "request_id,action,detail,trace_id) values (?,?,'USER',?,null,?,?,?,?)",
        tenantId,
        actorId,
        schoolId,
        requestId,
        action,
        detail.length() > 300 ? detail.substring(0, 300) : detail,
        RequestTrace.id());
  }

  private Campaign view(Record row) {
    return new Campaign(
        row.get("id", UUID.class),
        row.get("school_id", UUID.class),
        row.get("name", String.class),
        row.get("channel_id", UUID.class),
        row.get("channel_name", String.class),
        row.get("start_date", LocalDate.class),
        row.get("end_date", LocalDate.class),
        row.get("status", String.class),
        row.get("budget_amount", BigDecimal.class),
        row.get("actual_amount", BigDecimal.class),
        row.get("participant_count", Integer.class),
        row.get("owner_id", UUID.class),
        row.get("owner_name", String.class),
        row.get("note", String.class),
        row.get("version", Long.class),
        row.get("created_at", OffsetDateTime.class),
        row.get("updated_at", OffsetDateTime.class));
  }

  private static long longValue(Record row, String field) {
    var value = row.get(field, Long.class);
    return value == null ? 0 : value;
  }

  /** 转化率 = 转学员数 / 登记客户数，保留四位小数；没有登记客户时为 0.0000。 */
  private static BigDecimal conversionRate(long converted, long registered) {
    if (registered == 0) return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
    return BigDecimal.valueOf(converted)
        .divide(BigDecimal.valueOf(registered), 4, RoundingMode.HALF_UP);
  }

  /** 单客成本 = 实际成本 / 登记客户数，保留四位小数；没有登记客户时为空。 */
  private static BigDecimal costPerCustomer(BigDecimal actual, long registered) {
    if (registered == 0) return null;
    var total = actual == null ? BigDecimal.ZERO : actual;
    return total.divide(BigDecimal.valueOf(registered), 4, RoundingMode.HALF_UP);
  }

  private static String name(String value) {
    var result = value == null ? "" : value.strip();
    if (result.isEmpty()
        || result.length() > 120
        || result.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("活动名称必填且不得超过 120 字");
    return result;
  }

  private static String status(String value) {
    if (value == null || value.isBlank()) return null;
    var result = value.strip().toUpperCase(java.util.Locale.ROOT);
    if (!STATUSES.contains(result))
      throw new IllegalArgumentException("活动状态只能是 PLANNED、ACTIVE 或 CLOSED");
    return result;
  }

  private static BigDecimal amount(BigDecimal value, String field) {
    if (value == null) return null;
    if (value.signum() < 0 || value.compareTo(MAX_AMOUNT) > 0)
      throw new IllegalArgumentException(field + "必须在 0 到 999999999999.99 之间");
    if (value.stripTrailingZeros().scale() > 2)
      throw new IllegalArgumentException(field + "最多两位小数");
    return value.setScale(2, RoundingMode.UNNECESSARY);
  }

  private static Integer participantCount(Integer value) {
    if (value == null) return null;
    if (value < 0 || value > MAX_PARTICIPANTS)
      throw new IllegalArgumentException("活动参与人数必须在 0 到 1000000 之间");
    return value;
  }

  /** 备注传空字符串表示清空；传空保留原值。 */
  private static String note(String value) {
    if (value == null) return null;
    var result = value.strip();
    if (result.length() > 500 || result.codePoints().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("活动备注不得超过 500 字");
    return result.isEmpty() ? null : result;
  }
}
