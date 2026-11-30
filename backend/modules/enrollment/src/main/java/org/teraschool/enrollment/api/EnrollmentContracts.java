package org.teraschool.enrollment.api;

import java.util.List;
import java.util.UUID;

public interface EnrollmentContracts {
  record ContractTemplate(long revision, String title, String terms) {}

  record PublishContractTemplate(Long expectedRevision, String title, String terms) {}

  record ContractEnrollmentOption(
      UUID id, String productName, String enrollmentDate, String amount) {}

  record ContractSummary(
      UUID id,
      String number,
      String status,
      Long templateRevision,
      String signedOn,
      String externalNumber,
      boolean generated,
      List<ContractEnrollmentOption> covered) {}

  record ContractContext(
      boolean canWrite,
      long templateRevision,
      List<ContractEnrollmentOption> options,
      List<ContractSummary> contracts) {}

  record CreateContract(UUID requestId, List<UUID> enrollmentIds, Long templateRevision) {}

  record ContractOriginal(String fileName, byte[] content) {}

  ContractTemplate template(UUID schoolId);

  ContractTemplate publish(UUID schoolId, PublishContractTemplate input);

  ContractContext context(UUID enrollmentId);

  ContractSummary generate(UUID enrollmentId, CreateContract input);

  ContractSummary importSigned(
      UUID enrollmentId,
      UUID requestId,
      List<UUID> enrollmentIds,
      String signedOn,
      String externalNumber,
      byte[] pdf);

  ContractSummary recordSignature(UUID contractId, String signedOn, byte[] pdf);

  ContractOriginal download(UUID contractId, boolean signed);
}
