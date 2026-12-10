package org.teraschool.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.teraschool.organization.api.OrganizationStateCheck;
import org.teraschool.organization.internal.OrganizationStateChecks;

/** 阻断排序在缺省定位信息时仍稳定，不能因截断行 reference/resourceId 为空而 NPE。 */
class OrganizationStateChecksTest {
  @Test
  void sortsMissingReferenceAndResourceIdLast() {
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    var school = UUID.randomUUID();
    OrganizationStateCheck check =
        new OrganizationStateCheck() {
          @Override
          public String source() {
            return "test.blockers";
          }

          @Override
          public List<Blocker> blockers(Scope scope) {
            return List.of(
                new Blocker("A", "C", "有单号", first, "b", "OPEN", school, null),
                new Blocker("A", "C", "缺单号", second, null, "OPEN", school, null),
                new Blocker("A", "C", "截断行", null, null, "OPEN", school, null));
          }
        };

    var result = new OrganizationStateChecks(List.of(check)).blockers(school, null);

    assertThat(result)
        .extracting(OrganizationStateCheck.Blocker::reference)
        .containsExactly("b", null, null);
    assertThat(result)
        .extracting(OrganizationStateCheck.Blocker::resourceId)
        .containsExactly(first, second, null);
  }
}
