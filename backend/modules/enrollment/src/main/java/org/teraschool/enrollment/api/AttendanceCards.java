package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

/** 听课证模板、变量目录与按报名签发。模板发布后冻结版本，已签发的证固化模板与业务快照。 */
public interface AttendanceCards {
  /** 模板变量：code 是正文里的双花括号变量名，example 是渲染示例。 */
  record VariableDefinition(String code, String label, String example) {}

  record VariableCatalog(List<VariableDefinition> variables) {
    public VariableCatalog {
      variables = List.copyOf(variables);
    }
  }

  /** campusId 为空表示学校默认模板，非空表示该校区覆盖模板。 */
  record CardTemplateVersion(
      UUID templateId,
      UUID schoolId,
      UUID campusId,
      String campusName,
      String name,
      long revision,
      String title,
      String body,
      String status,
      boolean schoolDefault,
      boolean active) {}

  record TemplateCampusOption(UUID id, String name) {}

  record CardTemplateCatalog(
      List<CardTemplateVersion> templates,
      List<TemplateCampusOption> campuses,
      List<VariableDefinition> variables,
      boolean canMaintain) {
    public CardTemplateCatalog {
      templates = List.copyOf(templates);
      campuses = List.copyOf(campuses);
      variables = List.copyOf(variables);
    }
  }

  record SaveCardTemplate(
      UUID templateId,
      Long expectedRevision,
      String name,
      UUID campusId,
      boolean defaultTemplate,
      boolean active,
      String title,
      String body) {}

  record PublishCardTemplate(Long expectedRevision) {}

  record CardPreviewRequest(UUID templateId, long revision, UUID enrollmentId) {}

  record CardDocument(String fileName, byte[] content) {}

  record CreateAttendanceCard(UUID requestId, UUID templateId, Long templateRevision) {}

  record VoidAttendanceCard(String reason) {}

  record AttendanceCardSummary(
      UUID id,
      String number,
      UUID enrollmentId,
      UUID templateId,
      long templateRevision,
      String templateName,
      String status,
      String studentName,
      String className,
      String courseName,
      String hours,
      String validFrom,
      String validUntil,
      String campusName,
      String schoolName,
      String issuedOn,
      String voidReason,
      boolean downloadable) {}

  record AttendanceCardContext(
      UUID schoolId,
      boolean canWrite,
      boolean canVoid,
      boolean enrollmentActive,
      List<AttendanceCardSummary> cards,
      List<CardTemplateVersion> templates) {
    public AttendanceCardContext {
      cards = List.copyOf(cards);
      templates = List.copyOf(templates);
    }
  }

  VariableCatalog variables();

  CardTemplateCatalog templateCatalog(UUID schoolId);

  CardTemplateVersion saveTemplate(UUID schoolId, SaveCardTemplate input);

  CardTemplateVersion publishTemplate(UUID schoolId, UUID templateId, PublishCardTemplate input);

  CardDocument previewTemplate(UUID schoolId, UUID templateId, CardPreviewRequest input);

  AttendanceCardContext context(UUID enrollmentId);

  AttendanceCardSummary generate(UUID enrollmentId, CreateAttendanceCard input);

  CardDocument download(UUID cardId);

  AttendanceCardSummary voidCard(UUID cardId, VoidAttendanceCard input);
}
