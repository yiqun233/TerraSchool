package org.teraschool.server;

import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import org.teraschool.organization.api.*;
import org.teraschool.organization.api.EmployeeAssignments.*;
import org.teraschool.organization.api.ResourceManagement.*;

@RestController
@RequestMapping(value = "/api/organization", produces = "application/json")
class ResourcesHttp {
  private final SchoolManagement schools;
  private final CampusLifecycle campuses;
  private final Geography geography;
  private final ResourceManagement resources;
  private final RoomAdministration rooms;
  private final TeacherQualifications qualifications;
  private final EmployeeAccountLinks links;
  private final PersonnelManagement personnel;
  private final PersonnelExternalProfile external;
  private final EmployeeAssignments employeeAssignments;
  private final EmployeeStatusBatches employeeStatusBatches;
  private final EmployeeSharing employeeSharing;
  private final TeacherSharing teacherSharing;

  ResourcesHttp(
      SchoolManagement schools,
      CampusLifecycle campuses,
      Geography geography,
      ResourceManagement resources,
      RoomAdministration rooms,
      TeacherQualifications qualifications,
      EmployeeAccountLinks links,
      PersonnelManagement personnel,
      PersonnelExternalProfile external,
      EmployeeAssignments employeeAssignments,
      EmployeeStatusBatches employeeStatusBatches,
      EmployeeSharing employeeSharing,
      TeacherSharing teacherSharing) {
    this.schools = schools;
    this.campuses = campuses;
    this.geography = geography;
    this.resources = resources;
    this.rooms = rooms;
    this.qualifications = qualifications;
    this.links = links;
    this.personnel = personnel;
    this.external = external;
    this.employeeAssignments = employeeAssignments;
    this.employeeStatusBatches = employeeStatusBatches;
    this.employeeSharing = employeeSharing;
    this.teacherSharing = teacherSharing;
  }

  @GetMapping("/employees/shares/targets")
  List<EmployeeSharing.EmployeeShareTarget> employeeShareTargets(
      @RequestParam UUID sourceSchoolId) {
    return employeeSharing.targetSchools(sourceSchoolId);
  }

  @GetMapping("/employees/{id}/shares")
  EmployeeSharing.EmployeeShares employeeShares(@PathVariable UUID id) {
    return employeeSharing.shares(id);
  }

  @PostMapping(value = "/employees/shares/preview", consumes = "application/json")
  EmployeeSharing.EmployeeSharePreview previewEmployeeShares(
      @RequestBody EmployeeSharing.EmployeeSharePreviewRequest input) {
    return employeeSharing.preview(input);
  }

  @PostMapping(value = "/employees/shares/batch", consumes = "application/json")
  EmployeeSharing.EmployeeShareBatchResult batchEmployeeShares(
      @RequestBody EmployeeSharing.EmployeeShareBatchRequest input) {
    return employeeSharing.batch(input);
  }

  @GetMapping("/teachers/shares/targets")
  List<TeacherSharing.TargetSchool> teacherShareTargets(@RequestParam UUID ownerSchoolId) {
    return teacherSharing.targetTeacherSchools(ownerSchoolId);
  }

  @GetMapping("/teachers/{id}/shares")
  TeacherSharing.Shares teacherShares(@PathVariable UUID id) {
    return teacherSharing.teacherShares(id);
  }

  @GetMapping("/teachers/{id}/shares/preview")
  TeacherSharing.Preview previewTeacherShare(
      @PathVariable UUID id,
      @RequestParam UUID targetSchoolId,
      @RequestParam TeacherSharing.Operation operation,
      @RequestParam Long expectedVersion) {
    return teacherSharing.preview(id, targetSchoolId, operation, expectedVersion);
  }

  @PostMapping(value = "/teachers/shares", consumes = "application/json")
  TeacherSharing.ChangeResult changeTeacherShare(@RequestBody TeacherSharing.Change input) {
    return teacherSharing.change(input);
  }

  @GetMapping("/schools/{schoolId}/teachers/{teacherId}/share-courses")
  TeacherSharing.Courses sharedTeacherCourses(
      @PathVariable UUID schoolId, @PathVariable UUID teacherId) {
    return teacherSharing.courses(teacherId, schoolId);
  }

  @PostMapping(
      value = "/schools/{schoolId}/teachers/{teacherId}/share-courses",
      consumes = "application/json")
  TeacherSharing.Courses updateSharedTeacherCourses(
      @PathVariable UUID schoolId,
      @PathVariable UUID teacherId,
      @RequestBody TeacherSharing.UpdateCourses input) {
    return teacherSharing.updateCourses(teacherId, schoolId, input);
  }

  @GetMapping("/employees/{id}/external-identifiers")
  PersonnelExternalProfile.ExternalProfileView external(@PathVariable UUID id) {
    return external.getExternalProfile(id);
  }

  @PostMapping(value = "/employees/{id}/external-identifiers", consumes = "application/json")
  PersonnelExternalProfile.ExternalProfileView external(
      @PathVariable UUID id, @RequestBody PersonnelExternalProfile.UpdateExternalProfile input) {
    return external.updateExternalProfile(id, input);
  }

  @GetMapping("/employees/{id}/personnel")
  PersonnelManagement.PersonnelView personnel(@PathVariable UUID id) {
    return personnel.getPersonnel(id);
  }

  @PostMapping(value = "/employees/{id}/personnel", consumes = "application/json")
  PersonnelManagement.PersonnelView personnel(
      @PathVariable UUID id, @RequestBody PersonnelManagement.UpdatePersonnel input) {
    return personnel.updatePersonnel(id, input);
  }

  @GetMapping("/employees/{id}/account-link")
  EmployeeAccountLinks.AccountLink link(@PathVariable UUID id) {
    return links.getLink(id);
  }

  @PostMapping(value = "/employees/{id}/account-link", consumes = "application/json")
  EmployeeAccountLinks.AccountLink link(
      @PathVariable UUID id, @RequestBody EmployeeAccountLinks.ChangeAccountLink input) {
    return links.changeLink(id, input);
  }

  @PostMapping(value = "/employees/{id}/account-onboarding", consumes = "application/json")
  EmployeeAccountLinks.AccountLink onboardEmployeeAccount(
      @PathVariable UUID id, @RequestBody EmployeeAccountLinks.CreateEmployeeAccount input) {
    return links.createAndLink(id, input);
  }

  @GetMapping("/teachers/{id}/qualification")
  TeacherQualifications.QualificationView qualification(@PathVariable UUID id) {
    return qualifications.getQualification(id);
  }

  @PostMapping(value = "/teachers/{id}/qualification/preview", consumes = "application/json")
  TeacherQualifications.QualificationPreview previewQualification(
      @PathVariable UUID id, @RequestBody TeacherQualifications.QualificationPreviewRequest input) {
    return qualifications.previewQualification(id, input);
  }

  @PostMapping(value = "/teachers/{id}/lifecycle/preview", consumes = "application/json")
  ResourceManagement.TeacherLifecyclePreview previewTeacherLifecycle(
      @PathVariable UUID id, @RequestBody ResourceManagement.TeacherLifecyclePreviewRequest input) {
    return resources.previewTeacherLifecycle(id, input);
  }

  @PostMapping(value = "/teachers/{id}/qualification", consumes = "application/json")
  TeacherQualifications.QualificationView qualification(
      @PathVariable UUID id, @RequestBody TeacherQualifications.UpdateQualification input) {
    return qualifications.updateQualification(id, input);
  }

  @GetMapping("/schools/{id}/teacher-course-check")
  TeacherQualifications.SchoolCourseCheckView courseCheck(@PathVariable UUID id) {
    return qualifications.getCourseCheck(id);
  }

  @GetMapping("/schools/{id}/teacher-course-check/preview")
  TeacherQualifications.CourseCheckPreview previewCourseCheck(
      @PathVariable UUID id, @RequestParam boolean enabled) {
    return qualifications.previewCourseCheck(id, enabled);
  }

  @PostMapping(value = "/schools/{id}/teacher-course-check", consumes = "application/json")
  TeacherQualifications.SchoolCourseCheckView courseCheck(
      @PathVariable UUID id, @RequestBody TeacherQualifications.UpdateCourseCheck input) {
    return qualifications.updateCourseCheck(id, input);
  }

  @GetMapping("/schools/{id}/teacher-courses")
  List<TeacherQualifications.CourseOption> teacherCourses(@PathVariable UUID id) {
    return qualifications.courseOptions(id);
  }

  @PostMapping(value = "/schools/{id}/teacher-courses/batch", consumes = "application/json")
  TeacherQualifications.CourseBatchResult batchTeacherCourses(
      @PathVariable UUID id, @RequestBody TeacherQualifications.CourseBatchRequest input) {
    return qualifications.batchUpdateCourses(id, input);
  }

  record SchoolCapabilities(boolean canCreate) {}

  @GetMapping("/schools/capabilities")
  SchoolCapabilities schoolCapabilities() {
    return new SchoolCapabilities(schools.canCreate());
  }

  @PostMapping(value = "/schools", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  OrganizationUnit createSchool(@RequestBody SchoolManagement.CreateSchool input) {
    return schools.createSchool(input);
  }

  @GetMapping("/schools/{id}")
  SchoolManagement.SchoolView school(@PathVariable UUID id) {
    return schools.getSchool(id);
  }

  @PostMapping(value = "/schools/{id}/update", consumes = "application/json")
  SchoolManagement.SchoolView updateSchool(
      @PathVariable UUID id, @RequestBody SchoolManagement.UpdateSchool input) {
    return schools.updateSchool(id, input);
  }

  @GetMapping("/schools/{id}/blockers")
  SchoolManagement.Blockers schoolBlockers(@PathVariable UUID id) {
    return schools.blockers(id);
  }

  @PostMapping(value = "/schools/{id}/status", consumes = "application/json")
  SchoolManagement.SchoolView updateSchoolStatus(
      @PathVariable UUID id, @RequestBody SchoolManagement.UpdateSchoolStatus input) {
    return schools.updateStatus(id, input);
  }

  @GetMapping("/schools/{id}/delete-blockers")
  SchoolManagement.DeletionPreview schoolDeletionBlockers(@PathVariable UUID id) {
    return schools.deletionPreview(id);
  }

  @PostMapping(value = "/schools/{id}/delete", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
  void deleteSchool(@PathVariable UUID id, @RequestBody SchoolManagement.DeleteSchool input) {
    schools.deleteSchool(id, input);
  }

  @PostMapping(value = "/schools/{id}/restore", consumes = "application/json")
  SchoolManagement.SchoolView restoreSchool(
      @PathVariable UUID id, @RequestBody SchoolManagement.RestoreSchool input) {
    return schools.restoreSchool(id, input);
  }

  @GetMapping("/schools/deleted")
  SchoolManagement.DeletedSchools deletedSchools() {
    return new SchoolManagement.DeletedSchools(schools.deletedSchools());
  }

  @GetMapping("/campuses/{id}/blockers")
  CampusLifecycle.CampusBlockers campusBlockers(@PathVariable UUID id) {
    return campuses.campusBlockers(id);
  }

  @PostMapping(value = "/campuses/{id}/status", consumes = "application/json")
  OrganizationUnit updateCampusStatus(
      @PathVariable UUID id, @RequestBody CampusLifecycle.UpdateCampusStatus input) {
    return campuses.updateCampusStatus(id, input);
  }

  @PostMapping(value = "/campuses/status/batch", consumes = "application/json")
  CampusLifecycle.BatchResult batchCampusStatus(@RequestBody CampusLifecycle.BatchRequest input) {
    return campuses.batchStatus(input);
  }

  @GetMapping("/geography/cities")
  java.util.List<Geography.CityView> cities(
      @RequestParam(defaultValue = "false") boolean includeInactive) {
    return geography.cities(includeInactive);
  }

  @GetMapping("/geography/cities/{code}")
  Geography.CityView city(@PathVariable String code) {
    return geography.city(code);
  }

  @PostMapping(value = "/geography/cities", consumes = "application/json")
  Geography.CityView updateCity(@RequestBody Geography.UpdateCity input) {
    return geography.updateCity(input);
  }

  @GetMapping("/resources/{kind}/capabilities")
  ResourceCapabilities capabilities(@PathVariable Kind kind) {
    return resources.capabilities(kind);
  }

  @GetMapping("/resources/ROOM/schools")
  java.util.List<ResourceOption> roomSchools(@RequestParam(defaultValue = "") String search) {
    return rooms.schools(search);
  }

  @GetMapping("/resources/ROOM/campuses")
  java.util.List<ResourceOption> roomCampuses(
      @RequestParam UUID schoolId, @RequestParam(defaultValue = "") String search) {
    return rooms.campuses(schoolId, search);
  }

  @GetMapping("/resources/{kind}")
  ResourcePage list(
      @PathVariable Kind kind,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(required = false) String search,
      @RequestParam(required = false) UUID campusId,
      @RequestParam(required = false) UUID departmentId,
      @RequestParam(required = false) String type,
      @RequestParam(required = false) Boolean active,
      @RequestParam(required = false) Boolean accountLinked,
      @RequestParam(required = false) String capacityStatus,
      @RequestParam(required = false) Boolean campusMissing,
      @RequestParam(required = false) Integer minCapacity,
      @RequestParam(required = false) Integer maxCapacity,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "20") int size) {
    if (kind == Kind.EMPLOYEE)
      return resources.listEmployees(
          new ResourceManagement.EmployeeFilter(
              search, schoolId, campusId, departmentId, type, active, accountLinked),
          page,
          size);
    if (kind == Kind.ROOM)
      return rooms.list(
          schoolId,
          new RoomAdministration.RoomFilter(
              search, campusId, active, capacityStatus, campusMissing, minCapacity, maxCapacity),
          page,
          size);
    if (kind == Kind.TEACHER)
      return resources.listTeachers(
          new ResourceManagement.TeacherFilter(search, schoolId, type, active), page, size);
    return resources.list(kind, schoolId, page, size);
  }

  @PostMapping(value = "/resources/ROOM/batch/preview", consumes = "application/json")
  RoomAdministration.RoomCapacityPreview previewRoomBatch(
      @RequestBody RoomAdministration.RoomCapacityPreviewRequest input) {
    return rooms.preview(input);
  }

  @PostMapping(value = "/resources/ROOM/batch", consumes = "application/json")
  RoomAdministration.RoomBatchResult batchRooms(
      @RequestBody RoomAdministration.RoomBatchRequest input) {
    return rooms.batch(input);
  }

  @PostMapping(value = "/resources/ROOM/lifecycle/preview", consumes = "application/json")
  RoomAdministration.RoomLifecyclePreview previewRoomLifecycle(
      @RequestBody RoomAdministration.RoomLifecyclePreviewRequest input) {
    return rooms.previewLifecycle(input);
  }

  @PostMapping(value = "/resources/ROOM/lifecycle/batch", consumes = "application/json")
  RoomAdministration.RoomLifecycleResult batchRoomLifecycle(
      @RequestBody RoomAdministration.RoomLifecycleRequest input) {
    return rooms.batchLifecycle(input);
  }

  /**
   * 所选员工批量改校区/部门；显式选择字段、同校、最多 100 名，逐项返回结果。
   *
   * <p>同一 requestId 原样重放返回已成功项并只续办失败项；换目标或成员重放 409。
   */
  @PostMapping(value = "/resources/EMPLOYEE/batch-assignment", consumes = "application/json")
  EmployeeAssignmentResult assignEmployees(@RequestBody EmployeeAssignmentRequest input) {
    return employeeAssignments.assign(input);
  }

  /** 读取当前账号的历史批量请求；撤权后拒绝，请求不存在返回 404。 */
  @GetMapping("/resources/EMPLOYEE/batch-assignment/{requestId}")
  org.springframework.http.ResponseEntity<EmployeeAssignmentResult> employeeAssignmentHistory(
      @PathVariable UUID requestId) {
    var result = employeeAssignments.history(requestId);
    if (result.isEmpty()) return org.springframework.http.ResponseEntity.status(404).build();
    return org.springframework.http.ResponseEntity.ok(result.get());
  }

  @PostMapping(value = "/resources/EMPLOYEE/batch-status/preview", consumes = "application/json")
  EmployeeStatusBatches.EmployeeStatusBatchPreview previewEmployeeStatusBatch(
      @RequestBody EmployeeStatusBatches.EmployeeStatusBatchPreviewRequest input) {
    return employeeStatusBatches.preview(input);
  }

  @PostMapping(value = "/resources/EMPLOYEE/batch-status", consumes = "application/json")
  EmployeeStatusBatches.EmployeeStatusBatchResult updateEmployeeStatusBatch(
      @RequestBody EmployeeStatusBatches.EmployeeStatusBatchRequest input) {
    return employeeStatusBatches.apply(input);
  }

  @GetMapping("/resources/EMPLOYEE/batch-status/{requestId}")
  org.springframework.http.ResponseEntity<EmployeeStatusBatches.EmployeeStatusBatchResult>
      employeeStatusBatchHistory(@PathVariable UUID requestId) {
    var result = employeeStatusBatches.history(requestId);
    if (result.isEmpty()) return org.springframework.http.ResponseEntity.status(404).build();
    return org.springframework.http.ResponseEntity.ok(result.get());
  }

  @GetMapping("/resources/{kind}/options")
  java.util.List<ResourceOption> options(
      @PathVariable Kind kind,
      @RequestParam String type,
      @RequestParam(required = false) UUID schoolId,
      @RequestParam(defaultValue = "") String search) {
    return resources.options(kind, type, schoolId, search);
  }

  /** 员工停用前的离职阻断预览；仅员工维护权限可用，提交仍由 update 在机构锁内复核。 */
  @GetMapping("/resources/EMPLOYEE/{id}/offboarding")
  EmployeeOffboardingPreview previewEmployeeOffboarding(@PathVariable UUID id) {
    return resources.previewOffboarding(id);
  }

  @PostMapping(value = "/resources/{kind}", consumes = "application/json")
  @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
  ResourceView create(@PathVariable Kind kind, @RequestBody CreateResource input) {
    return resources.create(kind, input);
  }

  @PostMapping(value = "/resources/{kind}/{id}/update", consumes = "application/json")
  ResourceView update(
      @PathVariable Kind kind, @PathVariable UUID id, @RequestBody UpdateResource input) {
    return resources.update(kind, id, input);
  }
}
