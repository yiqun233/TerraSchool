package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.PayrollOperations;
import org.teraschool.teaching.api.PayrollOperations.MyPayrollView;
import org.teraschool.teaching.api.PayrollOperations.PayRuleView;
import org.teraschool.teaching.api.PayrollOperations.PayrollRunView;
import org.teraschool.teaching.api.PayrollOperations.SavePayRule;

/** 教师课酬（H10-01）的 HTTP 端点：规则维护、按月生成与确认、课酬单查询与教师本人查询。 */
@RestController
@RequestMapping(value = "/api/teaching", produces = "application/json")
class PayrollHttp {
  private final PayrollOperations operations;

  PayrollHttp(PayrollOperations operations) {
    this.operations = operations;
  }

  /** 计酬规则列表；teacherId 为空返回本校全部规则，按生效日期倒序。 */
  @GetMapping("/pay-rules")
  List<PayRuleView> payRules(
      @RequestParam UUID schoolId, @RequestParam(required = false) UUID teacherId) {
    return operations.payRules(schoolId, teacherId);
  }

  /** 新增计酬规则；同一 requestId 重复提交按指纹幂等，作用域重复返回 PAY_RULE_EXISTS。 */
  @PostMapping(value = "/pay-rules", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  PayRuleView createPayRule(@RequestBody SavePayRule command) {
    return operations.createPayRule(command);
  }

  /** 修改计酬规则；必须带 expectedVersion，版本不一致返回 VERSION_CONFLICT。 */
  @PutMapping(value = "/pay-rules/{id}", consumes = "application/json")
  PayRuleView updatePayRule(@PathVariable UUID id, @RequestBody SavePayRule command) {
    return operations.updatePayRule(id, command);
  }

  /** 按月生成课酬单；同一请求号重放返回首次结果，已确认的课酬单不能重新生成。 */
  @PostMapping(value = "/payrolls/generate", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  PayrollRunView generate(@RequestBody GeneratePayroll command) {
    if (command == null) throw new IllegalArgumentException("需要生成指令");
    return operations.generate(command.schoolId(), command.period(), command.requestId());
  }

  /** 月度课酬单列表；period 为空返回本校全部月份。 */
  @GetMapping("/payrolls")
  List<PayrollRunView> payrolls(
      @RequestParam UUID schoolId, @RequestParam(defaultValue = "") String period) {
    return operations.payrolls(schoolId, period);
  }

  /** 确认课酬单并冻结明细；重复确认返回同一张已确认单。 */
  @PostMapping("/payrolls/{id}/confirm")
  PayrollRunView confirm(@PathVariable UUID id) {
    return operations.confirm(id);
  }

  /** 教师本人按登录账号查看本人月度课酬；账号未绑定教师返回 403。 */
  @GetMapping("/my-payroll")
  MyPayrollView myPayroll(@RequestParam String period) {
    return operations.myPayroll(period);
  }

  /** 生成指令体。 */
  record GeneratePayroll(UUID schoolId, String period, UUID requestId) {}
}
