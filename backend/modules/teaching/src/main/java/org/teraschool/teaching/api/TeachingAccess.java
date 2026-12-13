package org.teraschool.teaching.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 他域读取班级与在班学员的最小事实契约。
 *
 * <p>不做教务功能授权：调用方必须先完成自己的权限与数据范围检查，本契约依赖连接上的租户 RLS 与调用方事务。
 */
public interface TeachingAccess {
  record ClassRef(UUID id, UUID schoolId, String name, String status) {}

  record ClassStudent(UUID studentId, UUID enrollmentId, String studentName, boolean active) {}

  /** 在调用方事务内读取班级；不存在时抛出 AccessDeniedException。 */
  ClassRef requireClass(UUID classId);

  Map<UUID, ClassRef> classRefs(Collection<UUID> classIds);

  List<ClassRef> classes(UUID schoolId);

  List<ClassStudent> activeStudents(UUID classId);
}
