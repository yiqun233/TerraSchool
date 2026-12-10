import type { components } from "../../shared/generated/api";
import { BusinessAttachmentButton } from "../shared/BusinessAttachmentPanel";

type Resource = components["schemas"]["ResourceView"];

/** 人事附件共用业务附件的版本、重试、预览和授权复核流程。 */
export function PersonnelAttachments({ row }: { row: Resource }) {
  if (!row.id) return null;
  return (
    <BusinessAttachmentButton
      kind="PERSONNEL"
      ownerId={row.id}
      buttonLabel="档案附件"
      title={`档案附件：${row.name ?? "员工"}`}
    />
  );
}
