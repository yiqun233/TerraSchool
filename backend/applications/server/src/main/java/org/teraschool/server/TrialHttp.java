package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.admissions.api.TrialBooking;
import org.teraschool.admissions.api.TrialBookingCommands;
import org.teraschool.admissions.api.TrialBookingQueries;
import org.teraschool.admissions.api.TrialCourse;
import org.teraschool.admissions.api.TrialCourseCommands;
import org.teraschool.admissions.api.TrialCourseQueries;

/** 试听体验课接口：课程维护、预约签到与转报名。 */
@RestController
@RequestMapping(value = "/api/admissions", produces = "application/json")
class TrialHttp {
  private final TrialCourseCommands courseCommands;
  private final TrialCourseQueries courseQueries;
  private final TrialBookingCommands bookingCommands;
  private final TrialBookingQueries bookingQueries;
  private final TrialConversionService conversions;

  TrialHttp(
      TrialCourseCommands courseCommands,
      TrialCourseQueries courseQueries,
      TrialBookingCommands bookingCommands,
      TrialBookingQueries bookingQueries,
      TrialConversionService conversions) {
    this.courseCommands = courseCommands;
    this.courseQueries = courseQueries;
    this.bookingCommands = bookingCommands;
    this.bookingQueries = bookingQueries;
    this.conversions = conversions;
  }

  @GetMapping("/trial-courses")
  ResponseEntity<List<TrialCourse>> courses(@RequestParam UUID schoolId) {
    return noStore(courseQueries.list(schoolId));
  }

  @PostMapping(value = "/trial-courses", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  TrialCourse createCourse(@RequestBody TrialCourseCommands.CreateTrialCourse command) {
    return courseCommands.create(command);
  }

  @PutMapping(value = "/trial-courses/{id}", consumes = "application/json")
  TrialCourse updateCourse(
      @PathVariable UUID id, @RequestBody TrialCourseCommands.UpdateTrialCourse command) {
    return courseCommands.update(id, command);
  }

  @GetMapping("/trial-bookings")
  ResponseEntity<List<TrialBooking>> bookings(
      @RequestParam UUID schoolId,
      @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(required = false) String status) {
    return noStore(bookingQueries.list(schoolId, from, to, status));
  }

  @PostMapping(value = "/trial-bookings", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  TrialBooking book(@RequestBody TrialBookingCommands.CreateTrialBooking command) {
    return bookingCommands.book(command);
  }

  @PostMapping(value = "/trial-bookings/{id}/status", consumes = "application/json")
  TrialBooking changeStatus(
      @PathVariable UUID id, @RequestBody TrialBookingCommands.UpdateTrialStatus command) {
    return bookingCommands.changeStatus(id, command);
  }

  @PostMapping(value = "/trial-bookings/{id}/check-in", consumes = "application/json")
  TrialBooking checkIn(
      @PathVariable UUID id, @RequestBody TrialBookingCommands.TrialCheckIn command) {
    return bookingCommands.checkIn(id, command);
  }

  @PostMapping(value = "/trial-bookings/{id}/no-show", consumes = "application/json")
  TrialBooking noShow(
      @PathVariable UUID id, @RequestBody TrialBookingCommands.TrialCheckIn command) {
    return bookingCommands.noShow(id, command);
  }

  @PostMapping(value = "/trial-bookings/{id}/convert", consumes = "application/json")
  TrialConversionResult convert(@PathVariable UUID id, @RequestBody ConvertTrialBooking command) {
    return conversions.convert(id, command);
  }

  private static <T> ResponseEntity<T> noStore(T body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
