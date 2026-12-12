package org.teraschool.server;

import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.teraschool.enrollment.api.AttendanceCards;

/** 听课证模板与签发端点；模板范围（学校/校区）由模板记录自身承载，学校通过 school 参数指定。 */
@RestController
@RequestMapping(produces = "application/json")
class AttendanceCardHttp {
  private final AttendanceCards cards;

  AttendanceCardHttp(AttendanceCards cards) {
    this.cards = cards;
  }

  @GetMapping("/api/enrollment/attendance-card-variables")
  AttendanceCards.VariableCatalog variables() {
    return cards.variables();
  }

  @GetMapping("/api/enrollment/attendance-card-templates")
  AttendanceCards.CardTemplateCatalog templateCatalog(@RequestParam UUID school) {
    return cards.templateCatalog(school);
  }

  @PostMapping(value = "/api/enrollment/attendance-card-templates", consumes = "application/json")
  AttendanceCards.CardTemplateVersion createTemplate(
      @RequestParam UUID school, @RequestBody AttendanceCards.SaveCardTemplate input) {
    return cards.saveTemplate(school, input);
  }

  @PutMapping(
      value = "/api/enrollment/attendance-card-templates/{id}",
      consumes = "application/json")
  AttendanceCards.CardTemplateVersion saveTemplate(
      @RequestParam UUID school,
      @PathVariable UUID id,
      @RequestBody AttendanceCards.SaveCardTemplate input) {
    if (input == null || !id.equals(input.templateId()))
      throw new IllegalArgumentException("模板路径与请求身份不一致");
    return cards.saveTemplate(school, input);
  }

  @PostMapping(
      value = "/api/enrollment/attendance-card-templates/{id}/publish",
      consumes = "application/json")
  AttendanceCards.CardTemplateVersion publishTemplate(
      @RequestParam UUID school,
      @PathVariable UUID id,
      @RequestBody AttendanceCards.PublishCardTemplate input) {
    return cards.publishTemplate(school, id, input);
  }

  @PostMapping(
      value = "/api/enrollment/attendance-card-templates/{id}/preview",
      consumes = "application/json",
      produces = "application/pdf")
  ResponseEntity<byte[]> previewTemplate(
      @RequestParam UUID school,
      @PathVariable UUID id,
      @RequestBody AttendanceCards.CardPreviewRequest input) {
    var file = cards.previewTemplate(school, id, input);
    return AdmissionHttp.pdf(file.fileName(), file.content(), false);
  }

  @GetMapping("/api/enrollment/enrollments/{id}/attendance-cards")
  AttendanceCards.AttendanceCardContext context(@PathVariable UUID id) {
    return cards.context(id);
  }

  @PostMapping(
      value = "/api/enrollment/enrollments/{id}/attendance-cards",
      consumes = "application/json")
  AttendanceCards.AttendanceCardSummary generate(
      @PathVariable UUID id, @RequestBody AttendanceCards.CreateAttendanceCard input) {
    return cards.generate(id, input);
  }

  @GetMapping(value = "/api/enrollment/attendance-cards/{id}/file", produces = "application/pdf")
  ResponseEntity<byte[]> download(@PathVariable UUID id) {
    var file = cards.download(id);
    return AdmissionHttp.pdf(file.fileName(), file.content(), false);
  }

  @PostMapping(value = "/api/enrollment/attendance-cards/{id}/void", consumes = "application/json")
  AttendanceCards.AttendanceCardSummary voidCard(
      @PathVariable UUID id, @RequestBody AttendanceCards.VoidAttendanceCard input) {
    return cards.voidCard(id, input);
  }
}
