package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/** 班型目录查询。 */
public interface ClassModelQueries {
  List<ClassModel> classModels(UUID schoolId);
}
