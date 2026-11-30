package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.LessonCorrections;
import org.teraschool.teaching.api.LessonCorrections.*;

@RestController
@RequestMapping(value = "/api/teaching", produces = "application/json")
class LessonCorrectionHttp {
  private final LessonCorrections corrections;

  LessonCorrectionHttp(LessonCorrections corrections) {
    this.corrections = corrections;
  }

  @GetMapping("/schools/{schoolId}/corrections/pending")
  List<PendingLessonCorrection> pendingLessonCorrections(@PathVariable UUID schoolId) {
    return corrections.pending(schoolId);
  }

  @GetMapping("/lessons/{id}/corrections")
  LessonCorrectionContext lessonCorrectionContext(@PathVariable UUID id) {
    return corrections.context(id);
  }

  @PostMapping(value = "/lessons/{id}/corrections/preview", consumes = "application/json")
  LessonCorrectionPreview previewLessonCorrection(
      @PathVariable UUID id, @RequestBody PreviewLessonCorrection command) {
    return corrections.preview(id, command);
  }

  @PostMapping(value = "/lessons/{id}/corrections", consumes = "application/json")
  LessonCorrectionEntry requestLessonCorrection(
      @PathVariable UUID id, @RequestBody RequestLessonCorrection command) {
    return corrections.request(id, command);
  }

  @PostMapping(
      value = "/lessons/{id}/corrections/{correctionId}/review",
      consumes = "application/json")
  LessonCorrectionEntry reviewLessonCorrection(
      @PathVariable UUID id,
      @PathVariable UUID correctionId,
      @RequestBody ReviewLessonCorrection command) {
    return corrections.review(id, correctionId, command);
  }
}
