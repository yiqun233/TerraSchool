package org.teraschool.identity.api;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 登录日志查询：员工端与学员端共用 identity.login_event 一张事实表。
 *
 * <p>登录是“账号级”事实，事件本身不带学校归属，因此行过滤只有租户边界；传入的学校只用于校验查看者确实持有该学校的审计授权。
 */
public interface LoginEventQueries {
  /** 主体类型；学员端尚未开通，目前只有员工端会写入 EMPLOYEE。 */
  List<String> SUBJECT_TYPES = List.of("EMPLOYEE", "STUDENT");

  /** 单页上限；导出走 CSV 并受同步行数边界约束。 */
  int MAX_PAGE_SIZE = 200;

  /** 查询条件；时间按机构所在时区的自然日闭区间过滤。 */
  record LoginEventFilter(
      UUID schoolId,
      String subjectType,
      String login,
      Boolean succeeded,
      LocalDate from,
      LocalDate to,
      int page,
      int size) {}

  /** 一条登录尝试；失败原因只在失败记录上出现。 */
  record LoginEventRow(
      UUID id,
      String subjectType,
      UUID accountId,
      String login,
      boolean succeeded,
      String failureCode,
      String ip,
      String userAgent,
      OffsetDateTime occurredAt) {}

  record LoginEventPage(List<LoginEventRow> items, long total, int page, int size) {
    public LoginEventPage {
      items = List.copyOf(items);
    }
  }

  /** 审计页面可用的学校范围；学校名用于筛选下拉，不改变登录事件的行过滤口径。 */
  record LoginEventSchool(UUID id, String name) {}

  record LoginEventCapabilities(List<LoginEventSchool> schools) {
    public LoginEventCapabilities {
      schools = List.copyOf(schools);
    }
  }

  LoginEventCapabilities capabilities();

  LoginEventPage list(LoginEventFilter filter);

  String exportCsv(LoginEventFilter filter);
}
