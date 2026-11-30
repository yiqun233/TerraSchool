package org.teraschool.server;

import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.ConfirmAttendance;
import org.teraschool.teaching.api.LessonExceptionOperations;
import org.teraschool.teaching.api.LessonExceptionOperations.*;

@RestController
@RequestMapping(value = "/api/teaching", produces = "application/json")
class LessonExceptionHttp {
  private final LessonExceptionOperations operations;

  LessonExceptionHttp(LessonExceptionOperations operations) {
    this.operations = operations;
  }

  @GetMapping("/schools/{schoolId}/exception-policy/{classKind}")
  LessonExceptionPolicy lessonExceptionPolicy(
      @PathVariable UUID schoolId, @PathVariable String classKind) {
    return operations.policy(schoolId, classKind);
  }

  @PutMapping(
      value = "/schools/{schoolId}/exception-policy/{classKind}",
      consumes = "application/json")
  LessonExceptionPolicy publishLessonExceptionPolicy(
      @PathVariable UUID schoolId,
      @PathVariable String classKind,
      @RequestBody PublishLessonExceptionPolicy command) {
    return operations.publishPolicy(schoolId, classKind, command);
  }

  @GetMapping("/lessons/{id}/cancellation/preview")
  LessonCancellationPreview previewLessonCancellation(
      @PathVariable UUID id, @RequestParam CancellationCause cause) {
    return operations.previewCancellation(id, cause);
  }

  @PostMapping(value = "/lessons/{id}/cancellation", consumes = "application/json")
  LessonCancellationResult cancelLesson(
      @PathVariable UUID id, @RequestBody ConfirmLessonCancellation command) {
    return operations.cancel(id, command);
  }

  @GetMapping("/lessons/{id}/cancellation")
  LessonCancellationResult lessonCancellation(@PathVariable UUID id) {
    return operations.cancellation(id);
  }

  @PostMapping(value = "/lessons/{id}/attendance/preview", consumes = "application/json")
  LessonAttendancePreview previewLessonAttendance(
      @PathVariable UUID id, @RequestBody ConfirmAttendance command) {
    return operations.previewAttendance(id, command);
  }
}
