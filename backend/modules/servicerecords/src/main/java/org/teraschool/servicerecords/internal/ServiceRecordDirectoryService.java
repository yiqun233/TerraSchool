package org.teraschool.servicerecords.internal;

import java.util.List;
import java.util.UUID;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.CurrentActor;
import org.teraschool.platform.api.RequestTrace;
import org.teraschool.platform.api.TenantTransactions;
import org.teraschool.servicerecords.api.ServiceRecordDirectory;
import org.teraschool.teaching.api.TeachingAccess;

/** 服务记录表单的班级下拉：只要求学员查看范围，不额外放大权限。 */
@Service
public class ServiceRecordDirectoryService implements ServiceRecordDirectory {
  private final CurrentActor actors;
  private final TenantTransactions tx;
  private final TeachingAccess teaching;

  public ServiceRecordDirectoryService(
      CurrentActor actors, TenantTransactions tx, TeachingAccess teaching) {
    this.actors = actors;
    this.tx = tx;
    this.teaching = teaching;
  }

  @Override
  public List<ClassOption> classes(UUID schoolId) {
    if (schoolId == null) throw new IllegalArgumentException("需要学校");
    try (var trace = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      var scope = actors.requireResourceScope("STUDENT");
      return tx.execute(
          scope.tenantId(),
          () -> {
            var verified = actors.requireResourceScopeInTransaction("STUDENT");
            if (!verified.readableSchoolIds().contains(schoolId))
              throw new AccessDeniedException("无该学校的服务记录权限");
            return teaching.classes(schoolId).stream()
                .map(item -> new ClassOption(item.id(), item.name(), item.status()))
                .toList();
          });
    }
  }
}
