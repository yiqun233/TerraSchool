package org.teraschool.platform.api;

import java.util.UUID;

/** 供迁移应用通过统一私有附件存储导入历史人事附件。 */
public interface LegacyPersonnelAttachmentImporter {
  record ImportCommand(
      UUID schoolId,
      UUID employeeId,
      UUID attachmentId,
      UUID slotId,
      UUID requestId,
      String name,
      byte[] content,
      String sha256) {
    @Override
    public String toString() {
      return "ImportCommand[schoolId="
          + schoolId
          + ", employeeId="
          + employeeId
          + ", attachmentId="
          + attachmentId
          + ", requestId="
          + requestId
          + ", content=<redacted>]";
    }
  }

  UUID importPersonnelAttachment(ImportCommand command);
}
