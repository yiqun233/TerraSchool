package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

public interface NotificationSettings {
  record Recipient(UUID id, String targetType, UUID targetId, String name) {}

  record Candidate(String targetType, UUID targetId, String name) {}

  record SchoolOption(UUID id, String name) {}

  record View(
      UUID schoolId,
      String kind,
      String titleTemplate,
      String bodyTemplate,
      int version,
      List<String> variables,
      List<Recipient> additionalRecipients) {
    public View {
      variables = List.copyOf(variables);
      additionalRecipients = List.copyOf(additionalRecipients);
    }
  }

  record TemplateCommand(
      UUID schoolId,
      String kind,
      String titleTemplate,
      String bodyTemplate,
      Integer expectedVersion) {}

  record RecipientCommand(UUID schoolId, String kind, String targetType, UUID targetId) {}

  View get(UUID schoolId, String kind);

  List<SchoolOption> schools(String kind);

  List<Candidate> candidates(UUID schoolId, String kind, String search);

  View saveTemplate(TemplateCommand command);

  View addRecipient(RecipientCommand command);

  View removeRecipient(UUID recipientId);
}
