package org.teraschool.teaching.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import org.teraschool.identity.api.EntityIdScope;

/** 教务查询统一在分页、计数、聚合之前套用教学项目范围。 */
final class TeachingCurriculumScope {
  private TeachingCurriculumScope() {}

  static String predicate(EntityIdScope scope, String column, List<Object> arguments) {
    if (scope.unrestricted()) return "";
    if (scope.ids().isEmpty()) return " and false";
    var ids = scope.ids().stream().sorted().toList();
    arguments.addAll(ids);
    return " and "
        + column
        + " in ("
        + String.join(",", Collections.nCopies(ids.size(), "?"))
        + ")";
  }

  /** 班级可能关联多门课程。只有主课程和所有附加课程都在范围内时才返回班级， 这样课次、成员、统计等按班级展开的入口不会泄露范围外课程。 */
  static String classPredicate(EntityIdScope scope, String alias, List<Object> arguments) {
    if (scope.unrestricted()) return "";
    if (scope.ids().isEmpty()) return " and false";
    var ids = scope.ids().stream().sorted().toList();
    var marks = String.join(",", Collections.nCopies(ids.size(), "?"));
    arguments.addAll(ids);
    arguments.addAll(ids);
    return " and "
        + alias
        + ".curriculum_id in ("
        + marks
        + ") and not exists (select 1 from teaching.class_curriculum scoped_course"
        + " where scoped_course.class_id="
        + alias
        + ".id and scoped_course.curriculum_id not in ("
        + marks
        + "))";
  }

  static EntityIdScope union(EntityIdScope left, EntityIdScope right) {
    if (left.unrestricted() || right.unrestricted()) return EntityIdScope.all();
    var ids = new LinkedHashSet<>(left.ids());
    ids.addAll(right.ids());
    return new EntityIdScope(false, ids);
  }

  static List<Object> baseArguments(Object... values) {
    var result = new ArrayList<Object>();
    Collections.addAll(result, values);
    return result;
  }
}
