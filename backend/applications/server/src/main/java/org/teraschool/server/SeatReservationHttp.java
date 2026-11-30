package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.teaching.api.SeatReservations;

@RestController
@RequestMapping(value = "/api/teaching/classes/{classId}/seat-holds", produces = "application/json")
class SeatReservationHttp {
  private final SeatReservations reservations;

  SeatReservationHttp(SeatReservations reservations) {
    this.reservations = reservations;
  }

  @GetMapping
  List<SeatReservations.Seat> seats(@PathVariable UUID classId) {
    return reservations.seats(classId);
  }

  @PostMapping(consumes = "application/json")
  SeatReservations.Seat hold(
      @PathVariable UUID classId, @RequestBody SeatReservations.Place input) {
    return reservations.hold(classId, input);
  }

  @DeleteMapping("/{id}")
  ResponseEntity<Void> release(@PathVariable UUID classId, @PathVariable UUID id) {
    reservations.release(classId, id);
    return ResponseEntity.noContent().build();
  }
}
