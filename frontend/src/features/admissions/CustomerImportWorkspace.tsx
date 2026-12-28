import { DuplicateReviews } from "./DuplicateReviews";
import { useSchoolId } from "../../app/school";
import {
  Alert,
  Button,
  Input,
  Space,
  Switch,
  Table,
  Tag,
  Typography,
} from "antd";
import { parseCustomerCsv } from "./CustomerImportCsv";
import { useRef, useState } from "react";
import { api, csrf, saveBlob } from "../../shared/http";
import type { components } from "../../shared/generated/api";
import { Page, PageHeader, Panel, StatStrip } from "../../shared/ui/Page";
import { CustomerSchoolSelect, useCustomerSchools } from "./customerSchools";
import { newRequestId } from "../../shared/ids";
import { useSession } from "../../app/session";

type ImportRow = components["schemas"]["ImportRow"];
type Preview = components["schemas"]["ImportPreview"];
type Batch = components["schemas"]["ImportBatchView"];

/** 失败行导出走浏览器本地文件，不涉及服务端数据范围。 */
function csvCell(value: unknown) {
  const text = value == null ? "" : String(value);
  const escaped = text.replace(/"/g, '""');
  return /[",\n\r]/.test(escaped) ? `"${escaped}"` : escaped;
}

export function CustomerImportWorkspace({
  onUnauthorized,
}: {
  onUnauthorized: () => void;
}) {
  const schools = useCustomerSchools(onUnauthorized);
  const selection = useSchoolId();
  const current = selection[0] ?? schools.schools[0]?.id;
  return (
    <SchoolImport
      key={current}
      current={current}
      schools={schools}
      selection={selection}
      onUnauthorized={onUnauthorized}
    />
  );
}

function SchoolImport({
  current,
  schools,
  selection,
  onUnauthorized,
}: {
  current: string | undefined;
  schools: ReturnType<typeof useCustomerSchools>;
  selection: ReturnType<typeof useSchoolId>;
  onUnauthorized: () => void;
}) {
  const [, setSchoolId, globalSchool] = selection;
  const { permissions } = useSession();
  const canOverrideDuplicate = !!permissions?.grantedActions?.includes(
    "CUSTOMER_DUPLICATE_OVERRIDE",
  );
  const loadVersion = useRef(0);
  const [rows, setRows] = useState<ImportRow[]>([]);
  const [fileName, setFileName] = useState("");
  const [remark, setRemark] = useState("");
  const [allowDuplicate, setAllowDuplicate] = useState(false);
  const [duplicateReason, setDuplicateReason] = useState("");
  const [preview, setPreview] = useState<Preview | null>(null);
  const [batch, setBatch] = useState<Batch | null>(null);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [requestId, setRequestId] = useState(() => newRequestId());

  async function loadFile(file: File) {
    const version = ++loadVersion.current;
    setError("");
    setRows([]);
    setBatch(null);
    setPreview(null);
    setAllowDuplicate(false);
    setDuplicateReason("");
    setRemark("");
    setFileName(file.name);
    try {
      const text = await file.text();
      if (version === loadVersion.current) setRows(parseCustomerCsv(text));
    } catch (error) {
      if (version === loadVersion.current)
        setError(
          error instanceof Error
            ? error.message
            : "文件读取失败，请另存为 UTF-8 CSV 后重试。",
        );
    }
  }

  async function runPreview() {
    if (!current || rows.length === 0) {
      setError("请先选择学校并载入客户行。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/customers/imports/preview",
        {
          params: { query: { schoolId: current } },
          headers: { [token.headerName!]: token.token! },
          body: { rows },
        },
      );
      if (!response.ok || !data) {
        setError("预览失败，请核对权限与文件格式。");
        return;
      }
      setPreview(data);
      setRequestId(newRequestId());
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "预览失败");
    } finally {
      setBusy(false);
    }
  }

  async function commit() {
    if (!current || !preview || busy || rows.length === 0) return;
    if (allowDuplicate && !duplicateReason.trim()) {
      setError("申请重复登记时必须填写例外原因。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const token = await csrf();
      const { data, response } = await api.POST(
        "/api/admissions/customers/imports",
        {
          params: { query: { schoolId: current } },
          headers: { [token.headerName!]: token.token! },
          body: {
            requestId,
            fileName: fileName || "客户资源导入.csv",
            rows,
            remark: remark.trim() || undefined,
            allowDuplicate,
            duplicateReason: allowDuplicate
              ? duplicateReason.trim()
              : undefined,
          },
        },
      );
      if (response.status === 403) {
        setError("请核对本校客户导入及重复登记申请权限。");
        return;
      }
      if (response.status === 409) {
        setError("同一批次已提交过，请刷新批次结果或重新选择文件。");
        return;
      }
      if (!response.ok || !data) {
        setError("导入失败，请核对权限与数据。");
        return;
      }
      setBatch(data);
      setPreview(null);
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "导入失败");
    } finally {
      setBusy(false);
    }
  }

  function exportFailedRows() {
    const failed = (batch?.rows ?? []).filter(
      (row) => row.outcome !== "CREATED",
    );
    if (failed.length === 0) return;
    const lines = [
      ["行号", "姓名", "电话", "结论", "说明"].map(csvCell).join(","),
      ...failed.map((row) =>
        [row.rowNo, row.name, row.phone, row.outcome, row.message]
          .map(csvCell)
          .join(","),
      ),
    ];
    saveBlob(
      new Blob(["\uFEFF" + lines.join("\r\n")], {
        type: "text/csv;charset=utf-8",
      }),
      `${(batch?.fileName ?? "客户导入").replace(/\.csv$/i, "")}-失败行.csv`,
    );
  }

  return (
    <Page>
      <PageHeader
        title="客户资源批量导入"
        actions={
          current &&
          (canOverrideDuplicate ||
            permissions?.grantedActions?.includes("CUSTOMER_ASSIGN")) ? (
            <DuplicateReviews
              key={current}
              schoolId={current}
              onUnauthorized={onUnauthorized}
              onChange={async () => {
                if (batch?.id) {
                  const { data } = await api.GET(
                    "/api/admissions/customers/imports/{batchId}",
                    {
                      params: {
                        path: { batchId: batch.id },
                        query: { schoolId: current },
                      },
                    },
                  );
                  if (!data) throw new Error();
                  setBatch((old) => (old?.id === data.id ? data : old));
                }
              }}
            />
          ) : undefined
        }
        description="上传两列或三列 CSV（姓名,电话[,备注]），单次最多 500 行，先预览再确认。第三列备注只用于识别重复提交，不写入客户档案。重复号码默认跳过，新增客户归当前操作人，可再转派。"
      />
      {error ? (
        <Alert
          type="error"
          title={error}
          showIcon
          style={{ marginBottom: 12 }}
        />
      ) : null}
      <Panel ariaLabel="导入设置">
        <Space wrap>
          {!globalSchool && (
            <CustomerSchoolSelect
              schools={schools.schools}
              value={current}
              onChange={(value) => {
                setSchoolId(value);
                setPreview(null);
                setBatch(null);
              }}
            />
          )}
          <input
            aria-label="选择客户 CSV 文件"
            type="file"
            disabled={busy}
            accept=".csv,text/csv"
            onChange={(event) => {
              const file = event.target.files?.[0];
              event.target.value = "";
              if (file) void loadFile(file);
            }}
          />
          <Button
            disabled={busy || rows.length === 0}
            onClick={() => void runPreview()}
          >
            预览（{rows.length} 行）
          </Button>
          <Button
            type="primary"
            disabled={busy || rows.length === 0 || !preview}
            onClick={() => void commit()}
          >
            确认导入
          </Button>
        </Space>
        <Input.TextArea
          aria-label="导入备注"
          style={{ marginTop: 12 }}
          rows={2}
          maxLength={200}
          placeholder="批次备注（可选，进入审计）"
          value={remark}
          onChange={(event) => setRemark(event.target.value)}
        />
        {canOverrideDuplicate ? (
          <Space
            orientation="vertical"
            style={{ marginTop: 12, width: "100%" }}
          >
            <Space>
              <Switch
                checked={allowDuplicate}
                onChange={(checked) => {
                  setAllowDuplicate(checked);
                  if (!checked) setDuplicateReason("");
                }}
              />
              <Typography.Text>
                校内已有号码逐行申请主管审批，通过后由本人建档。文件内新增的重复号码仍跳过
              </Typography.Text>
            </Space>
            {allowDuplicate ? (
              <Input
                aria-label="重复客户例外原因"
                maxLength={200}
                placeholder="必填：例如家长用同一手机号给两个孩子报名"
                value={duplicateReason}
                onChange={(event) => setDuplicateReason(event.target.value)}
              />
            ) : null}
          </Space>
        ) : null}
      </Panel>
      {preview ? (
        <Panel ariaLabel="预览结果">
          <StatStrip
            items={[
              { label: "总行数", value: preview.total ?? 0 },
              { label: "可创建", value: preview.creatable ?? 0 },
              { label: "重复行（默认跳过）", value: preview.duplicate ?? 0 },
              { label: "需修正", value: preview.invalid ?? 0 },
            ]}
          />
          <Table
            scroll={{ x: 900 }}
            rowKey={(row) => String(row.rowNo)}
            dataSource={preview.rows ?? []}
            pagination={false}
            size="small"
            columns={[
              { title: "行号", dataIndex: "rowNo" },
              { title: "姓名", dataIndex: "name" },
              { title: "电话", dataIndex: "phone" },
              {
                title: "结论",
                dataIndex: "outcome",
                render: (value: string, row) => (
                  <Tag
                    color={
                      value === "CREATABLE"
                        ? "success"
                        : value === "DUPLICATE"
                          ? "warning"
                          : "error"
                    }
                  >
                    {value === "CREATABLE"
                      ? "可创建"
                      : value === "DUPLICATE"
                        ? allowDuplicate &&
                          row.errorCode === "DUPLICATE_EXISTING"
                          ? "申请审批"
                          : "重复跳过"
                        : "需修正"}
                  </Tag>
                ),
              },
              {
                title: "说明",
                dataIndex: "message",
                render: (msg, row) =>
                  allowDuplicate && row.errorCode === "DUPLICATE_EXISTING"
                    ? "提交后等待主管审批"
                    : msg,
              },
            ]}
          />
        </Panel>
      ) : null}
      {batch ? (
        <Panel ariaLabel="导入结果">
          <Space>
            <Typography.Title level={5} style={{ margin: 0 }}>
              批次结果：{batch.fileName}
            </Typography.Title>
            {batch.duplicateOverride ? (
              <Tag color="warning">重复行需主管审批</Tag>
            ) : null}
          </Space>
          <StatStrip
            items={[
              { label: "总行数", value: batch.totalRows ?? 0 },
              { label: "已创建", value: batch.createdRows ?? 0 },
              { label: "重复未建档", value: batch.duplicateRows ?? 0 },
              { label: "无效", value: batch.invalidRows ?? 0 },
            ]}
          />
          <Space style={{ marginBottom: 8 }}>
            <Button
              disabled={(batch.rows ?? []).every(
                (row) => row.outcome === "CREATED",
              )}
              onClick={exportFailedRows}
            >
              导出未创建行
            </Button>
          </Space>
          <Table
            scroll={{ x: 900 }}
            rowKey={(row) => String(row.rowNo)}
            dataSource={batch.rows ?? []}
            pagination={false}
            size="small"
            columns={[
              { title: "行号", dataIndex: "rowNo" },
              { title: "姓名", dataIndex: "name" },
              { title: "电话", dataIndex: "phone" },
              {
                title: "结论",
                dataIndex: "outcome",
                render: (value: string, row) =>
                  value === "CREATED"
                    ? "已创建"
                    : value === "INVALID"
                      ? "无效"
                      : value === "DUPLICATE"
                        ? row.errorCode === "DUPLICATE_PENDING"
                          ? "待审批"
                          : "重复未建档"
                        : value,
              },
              { title: "说明", dataIndex: "message" },
            ]}
          />
        </Panel>
      ) : null}
    </Page>
  );
}
