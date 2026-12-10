package org.teraschool.server;

import java.time.YearMonth;
import java.util.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.finance.api.*;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.TenantTransactions;

/** 组合财务、资金和教务公开查询契约，生成不含业务明细的锁月前待办预览。 */
@Service
public class FinancePeriodPreview implements PeriodLockPreviewQueries {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final PeriodQueries periods;
  private final List<PeriodWorkItemsProvider> providers;

  public FinancePeriodPreview(
      CurrentActor actors,
      TenantTransactions tx,
      PeriodQueries periods,
      List<PeriodWorkItemsProvider> providers) {
    this.actors = actors;
    this.tx = tx;
    this.periods = periods;
    this.providers = List.copyOf(providers);
  }

  @Override
  public PeriodLockPreview preview(UUID schoolId, String value) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    var scope = actors.requireResourceScope("PERIOD");
    if (!scope.readableSchoolIds().contains(schoolId))
      throw new AccessDeniedException("无该学校的期间读取权限");
    var month = month(value);
    var readableByAction = readableSchoolsByAction();
    return tx.execute(
        scope.tenantId(), () -> previewInTransaction(schoolId, month, readableByAction, null));
  }

  @Override
  public List<PeriodLockPreview> preview(PeriodBatchPreviewRequest request) {
    validate(request);
    var scope = actors.requireResourceScope("PERIOD");
    if (!scope.readableSchoolIds().containsAll(request.schoolIds()))
      throw new AccessDeniedException("无部分学校的期间读取权限");
    var months = request.periods().stream().map(FinancePeriodPreview::month).toList();
    var readableByAction = readableSchoolsByAction();
    return tx.execute(
        scope.tenantId(),
        () -> {
          var periodCache = new HashMap<String, Map<String, PeriodView>>();
          var result = new ArrayList<PeriodLockPreview>();
          for (var schoolId : request.schoolIds())
            for (var month : months)
              result.add(previewInTransaction(schoolId, month, readableByAction, periodCache));
          return List.copyOf(result);
        });
  }

  private PeriodLockPreview previewInTransaction(
      UUID schoolId,
      YearMonth month,
      Map<String, Set<UUID>> readableByAction,
      Map<String, Map<String, PeriodView>> periodCache) {
    PeriodView current;
    if (periodCache == null) {
      current = currentPeriod(schoolId, month);
    } else {
      var year = Integer.toString(month.getYear());
      var byMonth =
          periodCache.computeIfAbsent(
              schoolId + ":" + year,
              ignored ->
                  periods.periods(schoolId, year).stream()
                      .collect(
                          java.util.stream.Collectors.toMap(PeriodView::period, item -> item)));
      current = byMonth.get(month.toString());
    }
    if (current == null)
      current = new PeriodView(schoolId, month.toString(), "OPEN", null, null, null, 0);
    var pending = new ArrayList<PeriodWorkItem>();
    for (var provider : providers)
      if (readableByAction.getOrDefault(provider.requiredAction(), Set.of()).contains(schoolId))
        pending.addAll(provider.pending(schoolId, month));
    return new PeriodLockPreview(current, pending);
  }

  private PeriodView currentPeriod(UUID schoolId, YearMonth month) {
    return periods.periods(schoolId, Integer.toString(month.getYear())).stream()
        .filter(item -> item.period().equals(month.toString()))
        .findFirst()
        .orElse(null);
  }

  private Map<String, Set<UUID>> readableSchoolsByAction() {
    var result = new HashMap<String, Set<UUID>>();
    for (var provider : providers)
      result.computeIfAbsent(provider.requiredAction(), this::allowedSchools);
    return result;
  }

  private Set<UUID> allowedSchools(String action) {
    try {
      return actors.requireAction(action).schools();
    } catch (AccessDeniedException denied) {
      return Set.of();
    }
  }

  private static void validate(PeriodBatchPreviewRequest request) {
    if (request == null
        || request.schoolIds() == null
        || request.periods() == null
        || request.schoolIds().isEmpty()
        || request.periods().isEmpty()
        || request.schoolIds().size() > 100
        || request.periods().size() > 12
        || (long) request.schoolIds().size() * request.periods().size() > 100)
      throw new IllegalArgumentException("批量预览须包含 1 至 100 个学校月份");
    if (request.schoolIds().stream().anyMatch(Objects::isNull)
        || request.periods().stream().anyMatch(Objects::isNull)
        || new HashSet<>(request.schoolIds()).size() != request.schoolIds().size())
      throw new IllegalArgumentException("学校或月份重复或为空");
    if (request.periods().stream().map(FinancePeriodPreview::month).distinct().count()
        != request.periods().size()) throw new IllegalArgumentException("月份重复");
  }

  private static YearMonth month(String value) {
    if (value == null || !value.matches("\\d{4}-(0[1-9]|1[0-2])"))
      throw new IllegalArgumentException("期间须为 YYYY-MM");
    return YearMonth.parse(value);
  }
}
