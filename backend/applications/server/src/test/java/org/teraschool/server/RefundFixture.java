package org.teraschool.server;

import java.util.*;
import java.util.function.Supplier;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.teraschool.approval.api.*;

final class RefundFixture {
  static UUID user(UUID tenant, UUID school, String permission) {
    try {
      var id = UUID.randomUUID();
      EngineeringTest.update(
          "insert into identity.account(id,tenant_id,login,password_hash) values (?,?,?,?)",
          id,
          tenant,
          "rf" + id.toString().substring(0, 12),
          "{noop}" + id);
      for (var code : List.of("APPROVAL_READ", permission))
        EngineeringTest.update(
            "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
            tenant,
            id,
            school,
            code);
      return id;
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  static <T> T as(UUID id, Supplier<T> fn) {
    var previous = SecurityContextHolder.getContext();
    var ctx = SecurityContextHolder.createEmptyContext();
    ctx.setAuthentication(
        new UsernamePasswordAuthenticationToken(EngineeringTest.principal(id), null, List.of()));
    SecurityContextHolder.setContext(ctx);
    try {
      return fn.get();
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }

  static UUID approved(
      ApprovalCommands commands, UUID tenant, UUID school, UUID enrollment, String amount) {
    return approved(commands, tenant, school, enrollment, amount, "CASH_REFUND");
  }

  static UUID approved(
      ApprovalCommands commands,
      UUID tenant,
      UUID school,
      UUID enrollment,
      String amount,
      String action) {
    return approved(commands, tenant, school, enrollment, amount, action, null, null);
  }

  static UUID approved(
      ApprovalCommands commands,
      UUID tenant,
      UUID school,
      UUID enrollment,
      String amount,
      String action,
      UUID subject,
      String extra) {
    var approver = user(tenant, school, "APPROVAL_DECIDE");
    var finance = user(tenant, school, "APPROVAL_DECIDE");
    if ("SERVICE_FEE_REFUND".equals(action)) {
      try {
        for (var account : List.of(approver, finance))
          for (var permission : List.of("SERVICE_FEE_REVIEW", "SERVICE_FEE_FINANCE_APPROVE"))
            EngineeringTest.update(
                "insert into identity.account_permission(tenant_id,account_id,school_id,action,effect) values (?,?,?,?,'ALLOW')",
                tenant,
                account,
                school,
                permission);
      } catch (Exception ex) {
        throw new IllegalStateException(ex);
      }
    }
    var request =
        as(
            user(tenant, school, "REFUND_APPLY"),
            () ->
                commands.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(),
                        enrollment,
                        action,
                        amount,
                        "退回原付款人",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        "CASH_REFUND".equals(action) ? "家长" : null,
                        "REFUND_HOURS".equals(action) ? extra : null,
                        subject,
                        "REFUND_HOURS".equals(action) ? null : extra)));
    var result =
        as(
            approver,
            () ->
                commands.decide(
                    request.id(), new DecideApproval(request.version(), "APPROVED", "核验")));
    if ("PENDING".equals(result.status()) && "SERVICE_FEE_REFUND".equals(action)) {
      return as(
              finance,
              () ->
                  commands.decide(
                      result.id(), new DecideApproval(result.version(), "APPROVED", "财务复核")))
          .id();
    }
    return result.id();
  }

  static UUID override(
      ApprovalCommands commands,
      UUID tenant,
      UUID school,
      UUID applicant,
      UUID enrollment,
      String amount,
      UUID course,
      String hours) {
    var decider = user(tenant, school, "APPROVAL_DECIDE");
    var req =
        as(
            applicant,
            () ->
                commands.request(
                    new CreateApprovalRequest(
                        UUID.randomUUID(),
                        enrollment,
                        "REFUND_HOURS",
                        amount,
                        "计价复核",
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        hours,
                        course,
                        null)));
    return as(
            decider,
            () -> commands.decide(req.id(), new DecideApproval(req.version(), "APPROVED", "同意")))
        .id();
  }
}
