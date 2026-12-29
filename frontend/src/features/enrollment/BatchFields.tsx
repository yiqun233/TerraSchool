import { useState } from "react";
import { priceLabel } from "../product/priceLabel";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Input, Select, Space } from "antd";
import { api } from "../../shared/http";
import { usePageActions } from "../../app/session";
import { EnrollmentStudentPicker } from "./EnrollmentStudentPicker";
type Row = { classId: string; priceVersionId: string };
interface Props {
  schoolId: string;
  student: string;
  campus: string;
  consultant: string;
  date: string;
  rows: Row[];
  busy: boolean;
  onStudent: (v: string) => void;
  onCampus: (v: string) => void;
  onConsultant: (v: string) => void;
  onDate: (v: string) => void;
  onRows: (v: Row[]) => void;
}
export function BatchFields({
  schoolId,
  student,
  campus,
  consultant,
  date,
  rows,
  busy,
  onStudent,
  onCampus,
  onConsultant,
  onDate,
  onRows,
}: Props) {
  const [studentCampus, setStudentCampus] = useState<string>();
  const effectiveCampus = campus || (student ? studentCampus : undefined);
  const actions = usePageActions();
  const readClasses = !!actions?.includes("TEACHING_READ");
  const classes = useQuery({
    queryKey: ["batch-classes", schoolId],
    enabled: readClasses,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/teaching/classes", {
        params: { query: { schoolId } },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取班级");
      return data;
    },
  });
  const prices = useQuery({
    queryKey: ["batch-prices", schoolId, effectiveCampus, date],
    enabled: !!date,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET("/api/product/sellable", {
        params: {
          query: { schoolId, on: date, campusId: effectiveCampus },
        },
        signal,
      });
      if (!response.ok || !data) throw new Error("无法读取可售价格");
      return data;
    },
  });
  const campuses = useQuery({
    queryKey: ["batch-campuses", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/enrollment/schools/{schoolId}/campuses",
        { params: { path: { schoolId } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取校区");
      return data;
    },
  });
  const advisors = useQuery({
    queryKey: ["batch-advisors", schoolId],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/enrollment/schools/{schoolId}/consultants",
        { params: { path: { schoolId } }, signal },
      );
      if (!response.ok || !data) throw new Error("无法读取顾问");
      return data;
    },
  });
  function clearPrices() {
    onRows(rows.map((r) => ({ ...r, priceVersionId: "" })));
  }
  const grid = {
    display: "grid",
    gridTemplateColumns: "repeat(auto-fit,minmax(min(100%,220px),1fr))",
    gap: 12,
    alignItems: "end",
  };
  return (
    <>
      <div style={grid}>
        <div>
          <EnrollmentStudentPicker
            schoolId={schoolId}
            disabled={busy}
            value={student || undefined}
            onChange={(id, nextCampus) => {
              if (!campus && effectiveCampus !== nextCampus) clearPrices();
              setStudentCampus(nextCampus);
              onStudent(id ?? "");
            }}
          />
        </div>
        <label>
          报名日期
          <Input
            type="date"
            disabled={busy}
            value={date}
            onChange={(e) => {
              onDate(e.target.value);
              clearPrices();
            }}
          />
        </label>
        <div>
          报名校区
          <Select
            aria-label="报名校区"
            style={{ width: "100%" }}
            allowClear
            disabled={busy}
            value={campus || undefined}
            placeholder="沿用学员档案校区"
            options={campuses.data?.map((x) => ({
              label: x.name,
              value: x.id,
            }))}
            onChange={(v) => {
              onCampus(v ?? "");
              clearPrices();
            }}
          />
        </div>
        <div>
          课程顾问
          <Select
            aria-label="课程顾问"
            style={{ width: "100%" }}
            allowClear
            disabled={busy}
            value={consultant || undefined}
            placeholder="未指定顾问"
            options={advisors.data?.map((x) => ({
              label: x.name,
              value: x.id,
            }))}
            onChange={(v) => onConsultant(v ?? "")}
          />
        </div>
      </div>
      {[classes, prices, campuses, advisors].map(
        (q) =>
          q.error && (
            <Alert
              key={q.error.message}
              type="warning"
              title={q.error.message}
              action={<Button onClick={() => void q.refetch()}>重试</Button>}
            />
          ),
      )}
      {!readClasses && (
        <Alert
          type="info"
          title="当前岗位无法浏览班级，请向教务确认本校班级编号。"
        />
      )}
      {rows.map((r, i) => {
        function patch(change: Partial<Row>) {
          onRows(rows.map((x, n) => (n === i ? { ...x, ...change } : x)));
        }
        return (
          <div key={i} style={grid}>
            <div>
              班级 {i + 1}
              {readClasses && !classes.error ? (
                <Select
                  aria-label={`班级 ${i + 1}`}
                  showSearch
                  optionFilterProp="label"
                  style={{ width: "100%" }}
                  disabled={busy}
                  value={r.classId || undefined}
                  placeholder="选择新班或已开班班级"
                  notFoundContent="没有可报名班级，请先完成班级审核"
                  options={classes.data
                    ?.filter(
                      (x) => x.status === "ACTIVE" || x.status === "STARTED",
                    )
                    .map((x) => ({
                      label: x.name,
                      value: x.id,
                    }))}
                  onChange={(classId) => patch({ classId })}
                />
              ) : (
                <Input
                  aria-label={`班级编号 ${i + 1}`}
                  placeholder="填写班级编号"
                  disabled={busy}
                  value={r.classId}
                  onChange={(e) => patch({ classId: e.target.value.trim() })}
                />
              )}
            </div>
            <div>
              产品与价格
              <Select
                aria-label={`产品与价格 ${i + 1}`}
                showSearch
                optionFilterProp="label"
                style={{ width: "100%" }}
                disabled={busy || !prices.isSuccess}
                value={r.priceVersionId || undefined}
                loading={prices.isFetching}
                placeholder="选择本校可售产品"
                options={prices.data
                  ?.filter((x) => Number(x.hours) > 0)
                  .map((x) => ({
                    value: x.priceVersionId,
                    label: `${x.productName} · ${priceLabel(x)}`,
                  }))}
                onChange={(priceVersionId) => patch({ priceVersionId })}
              />
            </div>
            {rows.length > 2 && (
              <Space>
                <Button
                  danger
                  disabled={busy}
                  onClick={() => onRows(rows.filter((_, n) => n !== i))}
                >
                  删除
                </Button>
              </Space>
            )}
          </div>
        );
      })}
    </>
  );
}
