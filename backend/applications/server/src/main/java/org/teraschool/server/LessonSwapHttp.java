package org.teraschool.server;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.LessonSwap;
import org.teraschool.teaching.api.LessonSwap.LessonSwapJournal;

/** 换课记录查询与导出：换出/换入课次、时间、操作人。 */
@RestController
@RequestMapping(value = "/api/teaching/lesson-swaps", produces = "application/json")
class LessonSwapHttp {
  private static final MediaType CSV = MediaType.parseMediaType("text/csv; charset=UTF-8");

  private final LessonSwap swaps;

  LessonSwapHttp(LessonSwap swaps) {
    this.swaps = swaps;
  }

  @GetMapping
  LessonSwapJournal lessonSwapJournal(
      @RequestParam UUID schoolId, @RequestParam String from, @RequestParam String to) {
    return swaps.journal(schoolId, from, to);
  }

  @GetMapping(value = "/export", produces = "text/csv; charset=UTF-8")
  ResponseEntity<String> exportLessonSwaps(
      @RequestParam UUID schoolId, @RequestParam String from, @RequestParam String to) {
    var csv = swaps.exportCsv(schoolId, from, to);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .contentType(CSV)
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment()
                .filename("换课记录-" + from + "_" + to + ".csv", StandardCharsets.UTF_8)
                .build()
                .toString())
        .body(csv);
  }
}
