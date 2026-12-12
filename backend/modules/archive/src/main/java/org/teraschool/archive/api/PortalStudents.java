package org.teraschool.archive.api;

import java.util.List;
import java.util.UUID;

/**
 * 门户账号可见的学员（供教学域组装家长课表）。
 *
 * <p>只按当前登录账号解析绑定关系：学员账号看到本人，家长账号看到未解除监护关系的学员， 员工账号返回空。这里不经过 STUDENT 资源权限，因为门户用户本来就没有档案权限，
 * “能看到谁”完全由绑定关系决定。
 */
public interface PortalStudents {
  List<PortalStudentRef> visible();

  record PortalStudentRef(UUID id, UUID schoolId, String studentNo, String name) {}
}
