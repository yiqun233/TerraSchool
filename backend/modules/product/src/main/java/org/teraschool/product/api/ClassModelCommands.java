package org.teraschool.product.api;

import java.util.List;
import java.util.UUID;

/** 班型目录命令；删除受班级引用校验拦截。 */
public interface ClassModelCommands {
  ClassModel createClassModel(CreateClassModel command);

  ClassModel updateClassModel(UUID id, UpdateClassModel command);

  List<ClassModel> importClassModels(ImportClassModels command);

  ClassModel deleteClassModel(UUID id, ExpectedVersion command);
}
