package org.teraschool.teaching.api;

import java.util.List;
import java.util.UUID;

public interface SeatReservations {
  record Place(UUID enrollmentId, String expiresOn) {}

  record Seat(UUID id, UUID classId, UUID enrollmentId, String expiresOn) {}

  List<Seat> seats(UUID classId);

  Seat hold(UUID classId, Place input);

  void release(UUID classId, UUID reservationId);
}
