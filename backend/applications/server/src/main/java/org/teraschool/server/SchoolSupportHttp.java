package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.teaching.api.SchoolSupport;
import org.teraschool.teaching.api.SchoolSupport.*;

@RestController
@RequestMapping("/api/teaching/support")
class SchoolSupportHttp {
  private final SchoolSupport support;

  SchoolSupportHttp(SchoolSupport support) {
    this.support = support;
  }

  @GetMapping("/schools")
  List<School> schools() {
    return support.schools();
  }

  @GetMapping
  Board board(@RequestParam UUID schoolId) {
    return support.board(schoolId);
  }

  @PostMapping
  void change(@RequestBody Change c) {
    support.change(c);
  }

  @GetMapping("/sms")
  List<SmsItem> sms(@RequestParam UUID schoolId) {
    return support.sms(schoolId, null);
  }

  @PostMapping("/sms")
  List<SmsItem> batch(@RequestBody Batch c) {
    if (c.changes() == null) throw new IllegalArgumentException("请选择课次");
    return support.sms(c.schoolId(), c.changes());
  }
}
