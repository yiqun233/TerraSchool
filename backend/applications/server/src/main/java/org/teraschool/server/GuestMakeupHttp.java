package org.teraschool.server;

import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.GuestMakeup;
import org.teraschool.teaching.api.GuestMakeup.*;

@RestController
@RequestMapping(value = "/api/teaching/lessons/{id}/guest-makeup", produces = "application/json")
class GuestMakeupHttp {
  private final GuestMakeup makeups;

  GuestMakeupHttp(GuestMakeup makeups) {
    this.makeups = makeups;
  }

  @GetMapping
  GuestMakeupOptions guestMakeupOptions(@PathVariable UUID id) {
    return makeups.options(id);
  }

  @PostMapping(consumes = "application/json")
  GuestMakeupReservation scheduleGuestMakeup(
      @PathVariable UUID id, @RequestBody ScheduleGuestMakeup command) {
    return makeups.schedule(id, command);
  }
}
