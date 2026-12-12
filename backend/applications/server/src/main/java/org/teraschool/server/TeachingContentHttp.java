package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.teraschool.teaching.api.Homework;
import org.teraschool.teaching.api.Homework.CreateHomework;
import org.teraschool.teaching.api.Homework.GradeSubmission;
import org.teraschool.teaching.api.Homework.HomeworkView;
import org.teraschool.teaching.api.Homework.SubmissionView;
import org.teraschool.teaching.api.Homework.SubmitHomework;
import org.teraschool.teaching.api.LessonContent;
import org.teraschool.teaching.api.LessonContent.LessonContentView;
import org.teraschool.teaching.api.LessonContent.PublishLessonContent;
import org.teraschool.teaching.api.LessonContent.SaveLessonContent;
import org.teraschool.teaching.api.LessonFeedback;
import org.teraschool.teaching.api.LessonFeedback.CreateLessonFeedback;
import org.teraschool.teaching.api.LessonFeedback.FeedbackTemplate;
import org.teraschool.teaching.api.LessonFeedback.FeedbackView;

/** 课堂内容、作业与反馈的 HTTP 适配：授权、版本与幂等都在应用服务内完成。 */
@RestController
@RequestMapping(produces = "application/json")
class TeachingContentHttp {
  private final LessonContent contents;
  private final Homework homeworks;
  private final LessonFeedback feedbacks;

  TeachingContentHttp(LessonContent contents, Homework homeworks, LessonFeedback feedbacks) {
    this.contents = contents;
    this.homeworks = homeworks;
    this.feedbacks = feedbacks;
  }

  /** 课次当前可见内容：有草稿给草稿，否则给最新已发布版本；都没有时响应体为空（200）。 */
  @GetMapping("/api/teaching/lessons/{id}/content")
  LessonContentView currentContent(@PathVariable UUID id) {
    return contents.current(id);
  }

  /** 单个课次的全部内容版本：草稿在前，其余按版本号倒序。 */
  @GetMapping("/api/teaching/lessons/{id}/content/history")
  List<LessonContentView> contentHistory(@PathVariable UUID id) {
    return contents.history(id);
  }

  /** 保存草稿；expectedVersion 传入当前版本号，null 表示新建。 */
  @PutMapping(value = "/api/teaching/lessons/{id}/content", consumes = "application/json")
  LessonContentView saveContent(@PathVariable UUID id, @RequestBody SaveLessonContent command) {
    return contents.saveDraft(id, command);
  }

  /** 发布草稿：生成新版本记录，发布后学员与家长可见。 */
  @PostMapping(value = "/api/teaching/content/{versionId}/publish", consumes = "application/json")
  LessonContentView publishContent(
      @PathVariable UUID versionId, @RequestBody PublishLessonContent command) {
    return contents.publish(versionId, command);
  }

  /** 按版本号读取历史内容。 */
  @GetMapping("/api/teaching/content/{versionId}")
  LessonContentView contentVersion(@PathVariable UUID versionId) {
    return contents.version(versionId);
  }

  /** 班级作业列表，含提交份数。 */
  @GetMapping("/api/teaching/homeworks")
  List<HomeworkView> homeworks(@RequestParam(required = false) UUID classId) {
    return homeworks.list(classId);
  }

  /** 布置作业；requestId 幂等。 */
  @PostMapping(value = "/api/teaching/homeworks", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  HomeworkView createHomework(@RequestBody CreateHomework command) {
    return homeworks.create(command);
  }

  @GetMapping("/api/teaching/homeworks/{id}")
  HomeworkView homework(@PathVariable UUID id) {
    return homeworks.get(id);
  }

  /** 作业的全部提交（教师视角）。 */
  @GetMapping("/api/teaching/homeworks/{id}/submissions")
  List<SubmissionView> submissions(@PathVariable UUID id) {
    return homeworks.submissions(id);
  }

  /** 学员提交作业；逾期提交标记「逾期」但不阻断。 */
  @PostMapping(value = "/api/teaching/homeworks/{id}/submissions", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  SubmissionView submitHomework(@PathVariable UUID id, @RequestBody SubmitHomework command) {
    return homeworks.submit(id, command);
  }

  /** 批改：评分与评语必填。 */
  @PostMapping(value = "/api/teaching/submissions/{id}/grade", consumes = "application/json")
  SubmissionView gradeSubmission(@PathVariable UUID id, @RequestBody GradeSubmission command) {
    return homeworks.grade(id, command);
  }

  /** 退回重交：必须写明退回原因。 */
  @PostMapping(value = "/api/teaching/submissions/{id}/return", consumes = "application/json")
  SubmissionView returnSubmission(@PathVariable UUID id, @RequestBody GradeSubmission command) {
    return homeworks.returnSubmission(id, command);
  }

  /** 内置反馈模板。 */
  @GetMapping("/api/teaching/feedback-templates")
  List<FeedbackTemplate> feedbackTemplates() {
    return feedbacks.templates();
  }

  /** 反馈列表：可按班级、课次与类型筛选。 */
  @GetMapping("/api/teaching/lesson-feedbacks")
  List<FeedbackView> feedbacks(
      @RequestParam(required = false) UUID classId,
      @RequestParam(required = false) UUID lessonId,
      @RequestParam(required = false) String kind) {
    return feedbacks.list(classId, lessonId, kind);
  }

  /** 登记反馈：授课反馈按课次、结课反馈按课次或班级。 */
  @PostMapping(value = "/api/teaching/lesson-feedbacks", consumes = "application/json")
  @ResponseStatus(HttpStatus.CREATED)
  FeedbackView createFeedback(@RequestBody CreateLessonFeedback command) {
    return feedbacks.create(command);
  }

  /** 班级维度的反馈清单（含结课反馈）。 */
  @GetMapping("/api/teaching/classes/{id}/feedbacks")
  List<FeedbackView> classFeedbacks(@PathVariable UUID id) {
    return feedbacks.list(id, null, null);
  }
}
