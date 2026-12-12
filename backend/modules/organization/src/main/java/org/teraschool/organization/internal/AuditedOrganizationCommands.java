package org.teraschool.organization.internal;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.context.annotation.Primary;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.teraschool.identity.api.*;
import org.teraschool.organization.api.*;
import org.teraschool.platform.api.*;

/** 围绕完整操作记录失败，HTTP和直接调用都走此公开契约；成功审计仍在业务事务内。 */
@Service
@Primary
public class AuditedOrganizationCommands
    implements OrganizationCommands,
        SchoolManagement,
        ResourceManagement,
        TeacherQualifications,
        EmployeeAccountLinks,
        PersonnelManagement,
        PersonnelAttachments,
        EmployeeEmailConfiguration,
        PersonnelExternalProfile,
        CampusLifecycle,
        CampusGroups,
        DepartmentManagement,
        RoomAdministration,
        EmployeeSharing,
        TeacherSharing {
  private final OrganizationMaintenance target;
  private final CurrentActor actors;
  private final FailureAudit failures;
  private final SchoolMaintenance schools;
  private final Resources resources;
  private final TeacherQualificationService qualifications;
  private final EmployeeAccountLinkService links;
  private final EmployeeAccountOnboardingService onboarding;
  private final PersonnelService personnel;
  private final PersonnelAttachmentService attachments;
  private final EmployeeEmailService email;
  private final PersonnelExternalService external;
  private final CampusGroupsService campusGroups;
  private final DepartmentMaintenance departments;
  private final RoomMaintenance roomMaintenance;
  private final EmployeeSharingService employeeSharing;
  private final TeacherSharingService teacherSharing;

  public AuditedOrganizationCommands(
      OrganizationMaintenance target,
      CurrentActor actors,
      FailureAudit failures,
      SchoolMaintenance schools,
      Resources resources,
      TeacherQualificationService qualifications,
      EmployeeAccountLinkService links,
      EmployeeAccountOnboardingService onboarding,
      PersonnelService personnel,
      PersonnelAttachmentService attachments,
      EmployeeEmailService email,
      PersonnelExternalService external,
      CampusGroupsService campusGroups,
      DepartmentMaintenance departments,
      RoomMaintenance roomMaintenance,
      EmployeeSharingService employeeSharing,
      TeacherSharingService teacherSharing) {
    this.target = target;
    this.actors = actors;
    this.failures = failures;
    this.schools = schools;
    this.resources = resources;
    this.qualifications = qualifications;
    this.links = links;
    this.onboarding = onboarding;
    this.personnel = personnel;
    this.attachments = attachments;
    this.email = email;
    this.external = external;
    this.campusGroups = campusGroups;
    this.departments = departments;
    this.roomMaintenance = roomMaintenance;
    this.employeeSharing = employeeSharing;
    this.teacherSharing = teacherSharing;
  }

  @Override
  public java.util.List<EmployeeSharing.EmployeeShareTarget> targetSchools(UUID sourceSchoolId) {
    return employeeSharing.targetSchools(sourceSchoolId);
  }

  @Override
  public EmployeeSharing.EmployeeShares shares(UUID employeeId) {
    return employeeSharing.shares(employeeId);
  }

  @Override
  public EmployeeSharing.EmployeeSharePreview preview(
      EmployeeSharing.EmployeeSharePreviewRequest input) {
    return employeeSharing.preview(input);
  }

  @Override
  public EmployeeSharing.EmployeeShareBatchResult batch(
      EmployeeSharing.EmployeeShareBatchRequest input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_EMPLOYEE_SHARE,
        input == null || input.employees().isEmpty()
            ? null
            : input.employees().getFirst().employeeId(),
        () -> employeeSharing.batch(input));
  }

  @Override
  public java.util.List<TeacherSharing.TargetSchool> targetTeacherSchools(UUID ownerSchoolId) {
    return teacherSharing.targetTeacherSchools(ownerSchoolId);
  }

  @Override
  public TeacherSharing.Shares teacherShares(UUID teacherId) {
    return teacherSharing.teacherShares(teacherId);
  }

  @Override
  public TeacherSharing.Preview preview(
      UUID teacherId,
      UUID targetSchoolId,
      TeacherSharing.Operation operation,
      Long expectedVersion) {
    return teacherSharing.preview(teacherId, targetSchoolId, operation, expectedVersion);
  }

  @Override
  public TeacherSharing.ChangeResult change(TeacherSharing.Change input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_TEACHER_SHARE,
        input == null ? null : input.teacherId(),
        () -> teacherSharing.change(input));
  }

  @Override
  public TeacherSharing.Courses courses(UUID teacherId, UUID targetSchoolId) {
    return teacherSharing.courses(teacherId, targetSchoolId);
  }

  @Override
  public TeacherSharing.Courses updateCourses(
      UUID teacherId, UUID targetSchoolId, TeacherSharing.UpdateCourses input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_TEACHER_SHARE,
        teacherId,
        () -> teacherSharing.updateCourses(teacherId, targetSchoolId, input));
  }

  public EmailConfigurationView getMyEmailConfiguration() {
    return email.get();
  }

  public EmailConfigurationView changeMyEmailConfiguration(ChangeEmailConfiguration input) {
    return invoke(FailureAudit.Action.EMPLOYEE_EMAIL_UPDATE, null, () -> email.change(input));
  }

  public ExternalProfileView getExternalProfile(UUID id) {
    return external.get(id);
  }

  public ExternalProfileView updateExternalProfile(UUID id, UpdateExternalProfile input) {
    return invoke(
        FailureAudit.Action.PERSONNEL_EXTERNAL_UPDATE, id, () -> external.update(id, input));
  }

  public java.util.List<CampusDistance> saveCampusDistances(
      UUID campusId, SaveCampusDistances command) {
    return invoke(
        FailureAudit.Action.CAMPUS_DISTANCE_UPDATE,
        campusId,
        () -> target.saveCampusDistances(campusId, command));
  }

  public CampusDistance saveCampusDistance(SaveCampusDistance command) {
    return invoke(
        FailureAudit.Action.CAMPUS_DISTANCE_UPDATE,
        command == null ? null : command.fromCampusId(),
        () -> target.saveCampusDistance(command));
  }

  public java.util.List<AttachmentView> listAttachments(UUID employee) {
    return attachments.list(employee);
  }

  public AttachmentView createAttachment(UUID employee, UploadAttachment input) {
    return invoke(
        FailureAudit.Action.PERSONNEL_ATTACHMENT_CREATE,
        employee,
        () -> attachments.create(employee, input));
  }

  public AttachmentContent readAttachment(UUID employee, UUID attachment) {
    return invoke(
        FailureAudit.Action.PERSONNEL_ATTACHMENT_READ,
        attachment,
        () -> attachments.read(employee, attachment));
  }

  public void removeAttachment(UUID employee, UUID attachment, RemoveAttachment input) {
    invoke(
        FailureAudit.Action.PERSONNEL_ATTACHMENT_REMOVE,
        attachment,
        () -> {
          attachments.remove(employee, attachment, input);
          return null;
        });
  }

  public PersonnelView getPersonnel(UUID id) {
    return personnel.get(id);
  }

  public PersonnelView updatePersonnel(UUID id, UpdatePersonnel input) {
    return invoke(FailureAudit.Action.PERSONNEL_UPDATE, id, () -> personnel.update(id, input));
  }

  public AccountLink getLink(UUID id) {
    return links.get(id);
  }

  public AccountLink changeLink(UUID id, ChangeAccountLink input) {
    return invoke(FailureAudit.Action.EMPLOYEE_ACCOUNT_BIND, id, () -> links.change(id, input));
  }

  public AccountLink createAndLink(UUID id, CreateEmployeeAccount input) {
    return invoke(
        FailureAudit.Action.EMPLOYEE_ACCOUNT_BIND, id, () -> onboarding.createAndLink(id, input));
  }

  public QualificationView getQualification(UUID id) {
    return qualifications.get(id);
  }

  @Override
  public QualificationPreview previewQualification(UUID id, QualificationPreviewRequest input) {
    return qualifications.preview(id, input);
  }

  public QualificationView updateQualification(UUID id, UpdateQualification input) {
    return invoke(
        FailureAudit.Action.TEACHER_QUALIFICATION_UPDATE,
        id,
        () -> qualifications.update(id, input));
  }

  @Override
  public SchoolCourseCheckView getCourseCheck(UUID schoolId) {
    return qualifications.getCourseCheck(schoolId);
  }

  @Override
  public CourseCheckPreview previewCourseCheck(UUID schoolId, boolean enabled) {
    return qualifications.previewCourseCheck(schoolId, enabled);
  }

  @Override
  public SchoolCourseCheckView updateCourseCheck(UUID schoolId, UpdateCourseCheck input) {
    return invoke(
        FailureAudit.Action.TEACHER_QUALIFICATION_UPDATE,
        schoolId,
        () -> qualifications.updateCourseCheck(schoolId, input));
  }

  @Override
  public List<TeacherQualifications.CourseOption> courseOptions(UUID schoolId) {
    return qualifications.courseOptions(schoolId);
  }

  @Override
  public CourseBatchResult batchUpdateCourses(UUID schoolId, CourseBatchRequest input) {
    return invoke(
        FailureAudit.Action.TEACHER_QUALIFICATION_UPDATE,
        schoolId,
        () -> qualifications.batchUpdateCourses(schoolId, input));
  }

  @Override
  public OrganizationUnit createChild(CreateOrganizationUnit command) {
    return invoke(FailureAudit.Action.ORGANIZATION_CREATE, null, () -> target.createChild(command));
  }

  @Override
  public OrganizationUnit rename(UUID id, RenameOrganizationUnit command) {
    return invoke(FailureAudit.Action.ORGANIZATION_RENAME, id, () -> target.rename(id, command));
  }

  public boolean canCreate() {
    return schools.canCreate();
  }

  public OrganizationUnit createSchool(SchoolManagement.CreateSchool input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_SCHOOL_CREATE, null, () -> schools.createSchool(input));
  }

  public SchoolView getSchool(UUID id) {
    return schools.getSchool(id);
  }

  public SchoolView updateSchool(UUID id, UpdateSchool input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_SCHOOL_UPDATE, id, () -> schools.updateSchool(id, input));
  }

  public Blockers blockers(UUID id) {
    return schools.blockers(id);
  }

  public SchoolView updateStatus(UUID id, UpdateSchoolStatus input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_SCHOOL_STATUS, id, () -> schools.updateStatus(id, input));
  }

  public SchoolManagement.DeletionPreview deletionPreview(UUID id) {
    return schools.deletionPreview(id);
  }

  public SchoolView deleteSchool(UUID id, SchoolManagement.DeleteSchool input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_SCHOOL_DELETE, id, () -> schools.deleteSchool(id, input));
  }

  public SchoolView restoreSchool(UUID id, SchoolManagement.RestoreSchool input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_SCHOOL_RESTORE,
        id,
        () -> schools.restoreSchool(id, input));
  }

  public List<SchoolManagement.DeletedSchool> deletedSchools() {
    return schools.deletedSchools();
  }

  @Override
  public CampusLifecycle.CampusBlockers campusBlockers(UUID id) {
    return target.campusBlockers(id);
  }

  @Override
  public OrganizationUnit updateCampusStatus(UUID id, UpdateCampusStatus input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_CAMPUS_STATUS,
        id,
        () -> target.updateCampusStatus(id, input));
  }

  @Override
  public CampusLifecycle.BatchResult batchStatus(CampusLifecycle.BatchRequest input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_CAMPUS_BATCH_STATUS,
        null,
        () -> target.batchStatus(input));
  }

  @Override
  public java.util.List<CampusGroupView> list(java.util.UUID schoolId, boolean includeInactive) {
    return campusGroups.list(schoolId, includeInactive);
  }

  @Override
  public CampusGroupView create(java.util.UUID schoolId, CampusGroupCreate input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_CAMPUS_GROUP_CREATE,
        schoolId,
        () -> campusGroups.create(schoolId, input));
  }

  @Override
  public CampusGroupView rename(java.util.UUID groupId, CampusGroupUpdate input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_CAMPUS_GROUP_UPDATE,
        groupId,
        () -> campusGroups.rename(groupId, input));
  }

  @Override
  public CampusGroupView changeStatus(java.util.UUID groupId, CampusGroupStatus input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_CAMPUS_GROUP_STATUS,
        groupId,
        () -> campusGroups.changeStatus(groupId, input));
  }

  @Override
  public CampusGroupAssignmentResult assign(java.util.UUID schoolId, CampusGroupAssignment input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_CAMPUS_GROUP_MEMBERS,
        input == null ? null : input.groupId(),
        () -> campusGroups.assign(schoolId, input));
  }

  @Override
  public DepartmentView create(DepartmentManagement.CreateDepartment input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_DEPARTMENT_CREATE, null, () -> departments.create(input));
  }

  @Override
  public DepartmentView update(UUID id, DepartmentManagement.UpdateDepartment input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_DEPARTMENT_UPDATE,
        id,
        () -> departments.update(id, input));
  }

  @Override
  public DepartmentView move(UUID id, DepartmentManagement.MoveDepartment input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_DEPARTMENT_PARENT, id, () -> departments.move(id, input));
  }

  @Override
  public DepartmentView changeStatus(UUID id, DepartmentManagement.UpdateDepartmentStatus input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_DEPARTMENT_STATUS,
        id,
        () -> departments.changeStatus(id, input));
  }

  @Override
  public DepartmentBlockers departmentBlockers(UUID id) {
    return departments.departmentBlockers(id);
  }

  @Override
  public DepartmentBlockers deletionBlockers(UUID id) {
    return departments.deletionBlockers(id);
  }

  @Override
  public DepartmentView delete(UUID id, DepartmentManagement.DeleteDepartment input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_DEPARTMENT_DELETE,
        id,
        () -> departments.delete(id, input));
  }

  @Override
  public DepartmentManagement.DepartmentBatchResult batchParent(
      DepartmentManagement.BatchDepartmentParent input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_PARENT,
        input == null ? null : input.parentId(),
        () -> departments.batchParent(input));
  }

  @Override
  public DepartmentManagement.DepartmentBatchResult batchStatus(
      DepartmentManagement.BatchDepartmentStatus input) {
    return invoke(
        FailureAudit.Action.ORGANIZATION_DEPARTMENT_BATCH_STATUS,
        null,
        () -> departments.batchStatus(input));
  }

  public ResourceManagement.ResourceCapabilities capabilities(ResourceManagement.Kind kind) {
    return resources.capabilities(kind);
  }

  public ResourceManagement.ResourcePage list(
      ResourceManagement.Kind kind, UUID school, int page, int size) {
    return resources.list(kind, school, page, size);
  }

  public ResourceManagement.ResourcePage listEmployees(
      ResourceManagement.EmployeeFilter filter, int page, int size) {
    return resources.listEmployees(filter, page, size);
  }

  public ResourceManagement.ResourcePage listTeachers(
      ResourceManagement.TeacherFilter filter, int page, int size) {
    return resources.listTeachers(filter, page, size);
  }

  public java.util.List<ResourceManagement.ResourceOption> options(
      ResourceManagement.Kind kind, String type, UUID school, String search) {
    return resources.options(kind, type, school, search);
  }

  @Override
  public java.util.List<ResourceManagement.ResourceOption> schools(String search) {
    return roomMaintenance.schools(search);
  }

  @Override
  public java.util.List<ResourceManagement.ResourceOption> campuses(UUID schoolId, String search) {
    return roomMaintenance.campuses(schoolId, search);
  }

  @Override
  public ResourceManagement.ResourcePage list(
      UUID schoolId, RoomAdministration.RoomFilter filter, int page, int size) {
    return roomMaintenance.list(schoolId, filter, page, size);
  }

  @Override
  public RoomAdministration.RoomCapacityPreview preview(
      RoomAdministration.RoomCapacityPreviewRequest request) {
    return invoke(
        FailureAudit.Action.ROOM_BATCH_PREVIEW, null, () -> roomMaintenance.preview(request));
  }

  @Override
  public RoomAdministration.RoomBatchResult batch(RoomAdministration.RoomBatchRequest request) {
    return invoke(FailureAudit.Action.ROOM_BATCH, null, () -> roomMaintenance.batch(request));
  }

  @Override
  public RoomAdministration.RoomLifecyclePreview previewLifecycle(
      RoomAdministration.RoomLifecyclePreviewRequest request) {
    return invoke(
        FailureAudit.Action.ROOM_LIFECYCLE_PREVIEW,
        null,
        () -> roomMaintenance.previewLifecycle(request));
  }

  @Override
  public RoomAdministration.RoomLifecycleResult batchLifecycle(
      RoomAdministration.RoomLifecycleRequest request) {
    return invoke(
        FailureAudit.Action.ROOM_LIFECYCLE, null, () -> roomMaintenance.batchLifecycle(request));
  }

  private FailureAudit.Action resourceAction(ResourceManagement.Kind kind, boolean create) {
    if (kind == null) throw new IllegalArgumentException("需要资源类型");
    return switch (kind) {
      case EMPLOYEE ->
          create ? FailureAudit.Action.EMPLOYEE_CREATE : FailureAudit.Action.EMPLOYEE_UPDATE;
      case TEACHER ->
          create ? FailureAudit.Action.TEACHER_CREATE : FailureAudit.Action.TEACHER_UPDATE;
      case ROOM -> create ? FailureAudit.Action.ROOM_CREATE : FailureAudit.Action.ROOM_UPDATE;
    };
  }

  public ResourceManagement.ResourceView create(
      ResourceManagement.Kind kind, ResourceManagement.CreateResource input) {
    return invoke(resourceAction(kind, true), null, () -> resources.create(kind, input));
  }

  public ResourceManagement.ResourceView update(
      ResourceManagement.Kind kind, UUID id, ResourceManagement.UpdateResource input) {
    return invoke(resourceAction(kind, false), id, () -> resources.update(kind, id, input));
  }

  public EmployeeOffboardingPreview previewOffboarding(UUID employeeId) {
    return resources.previewOffboarding(employeeId);
  }

  @Override
  public ResourceManagement.TeacherLifecyclePreview previewTeacherLifecycle(
      UUID teacherId, ResourceManagement.TeacherLifecyclePreviewRequest input) {
    return resources.previewTeacherLifecycle(teacherId, input);
  }

  private <T> T invoke(FailureAudit.Action action, UUID resource, Supplier<T> work) {
    try (var scope = RequestTrace.open(RequestTrace.Source.APPLICATION)) {
      try {
        T result = work.get();
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive()
            && org.springframework.transaction.support.TransactionSynchronizationManager
                .isSynchronizationActive()) {
          AuditSubject subject = subject();
          var trace = RequestTrace.id();
          var source = RequestTrace.source();
          var attempt = UUID.randomUUID();
          UUID affected =
              resource == null && result instanceof OrganizationUnit unit
                  ? unit.id()
                  : resource == null && result instanceof ResourceManagement.ResourceView item
                      ? item.id()
                      : resource;
          org.springframework.transaction.support.TransactionSynchronizationManager
              .registerSynchronization(
                  new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                      if (status == STATUS_COMMITTED) return;
                      String code =
                          status == STATUS_ROLLED_BACK
                              ? "TRANSACTION_ROLLED_BACK"
                              : "TRANSACTION_OUTCOME_UNKNOWN";
                      try {
                        failures.append(
                            new FailureAudit.Entry(
                                attempt,
                                trace,
                                subject == null ? null : subject.tenantId(),
                                subject == null ? null : subject.accountId(),
                                action,
                                source,
                                FailureAudit.Result.FAILED,
                                code,
                                affected));
                      } catch (AuditUnavailable unavailable) {
                        org.slf4j.LoggerFactory.getLogger(getClass())
                            .error("AUDIT_AFTER_COMPLETION_FAILED trace={} code={}", trace, code);
                      }
                    }
                  });
        }
        return result;
      } catch (RuntimeException error) {
        AuditSubject subject = null;
        try {
          subject = actors.auditSubject().orElse(null);
        } catch (RuntimeException unavailable) {
          /* 身份库故障时只记未知主体，不相信输入补全。 */
        }
        String code =
            error instanceof AccessDeniedException
                ? "ACCESS_DENIED"
                : error instanceof IllegalArgumentException
                    ? "INVALID_INPUT"
                    : error instanceof OrganizationConflict conflict
                        ? conflict.code()
                        : error instanceof OrganizationBlocked blocked
                            ? blocked.code()
                            : error instanceof EmployeeOffboardingBlocked blocked
                                ? blocked.code()
                                : "OPERATION_FAILED";
        failures.append(
            new FailureAudit.Entry(
                UUID.randomUUID(),
                RequestTrace.id(),
                subject == null ? null : subject.tenantId(),
                subject == null ? null : subject.accountId(),
                action,
                RequestTrace.source(),
                code.equals("OPERATION_FAILED")
                    ? FailureAudit.Result.FAILED
                    : FailureAudit.Result.REJECTED,
                code,
                resource));
        throw error;
      }
    }
  }

  private AuditSubject subject() {
    try {
      return actors.auditSubject().orElse(null);
    } catch (RuntimeException unavailable) {
      return null;
    }
  }
}
