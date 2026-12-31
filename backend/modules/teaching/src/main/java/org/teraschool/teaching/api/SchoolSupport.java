package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

public interface SchoolSupport {
  record School(UUID id, String name, boolean manage) {}

  record Person(UUID id, String name) {}

  record Event(String actor, String handler, String state, String note, String time) {}

  record Ticket(
      UUID id,
      String author,
      boolean mine,
      boolean assigned,
      String state,
      long version,
      List<Event> events) {}

  record Board(List<Person> handlers, List<Ticket> tickets) {}

  record Change(
      UUID schoolId, UUID ticketId, Long version, String action, UUID handler, String note) {}

  record SmsItem(
      UUID changeId, String teacher, String beforeTime, String afterTime, String status) {}

  record Batch(UUID schoolId, List<UUID> changes) {}

  List<School> schools();

  Board board(UUID schoolId);

  void change(Change command);

  List<SmsItem> sms(UUID schoolId, List<UUID> ids);
}
