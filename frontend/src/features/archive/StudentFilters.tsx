import { Button, Input, Select } from "antd";
import { FilterBar, FilterField } from "../../shared/ui/Page";

interface Props {
  search: string;
  setSearch: (value: string) => void;
  setKeyword: (value: string) => void;
  schoolId?: string;
  setSchoolId: (value: string | undefined) => void;
  readableSchools?: { id?: string; name?: string }[];
  reviewStatus: string;
  setReviewStatus: (value: string) => void;
  onFilter: () => void;
  onReset: () => void;
}
export function StudentFilters({
  search,
  setSearch,
  setKeyword,
  schoolId,
  setSchoolId,
  readableSchools,
  reviewStatus,
  setReviewStatus,
  onFilter,
  onReset,
}: Props) {
  return (
    <FilterBar>
      <FilterField label="学员">
        <Input.Search
          placeholder="按姓名、学员号或有权限的电话检索"
          allowClear
          value={search}
          enterButton="搜索"
          aria-label="搜索学员"
          style={{ width: 300, maxWidth: "100%" }}
          onChange={(event) => setSearch(event.target.value)}
          onSearch={(value) => {
            onFilter();
            setKeyword(value.trim());
          }}
        />
      </FilterField>
      {readableSchools && (
        <FilterField label="学校">
          <Select
            aria-label="归属学校"
            allowClear
            placeholder="全部学校"
            style={{ width: 160 }}
            value={schoolId}
            options={readableSchools.map((school) => ({
              value: school.id,
              label: school.name,
            }))}
            onChange={(value) => {
              setSchoolId(value);
              onFilter();
            }}
          />
        </FilterField>
      )}
      <FilterField label="审核状态">
        <Select
          aria-label="审核状态"
          allowClear
          placeholder="全部审核状态"
          style={{ width: 150 }}
          value={reviewStatus || undefined}
          options={[
            { value: "PENDING", label: "待审核" },
            { value: "APPROVED", label: "已通过" },
            { value: "INVALID", label: "已驳回" },
          ]}
          onChange={(value) => {
            setReviewStatus(value ?? "");
            onFilter();
          }}
        />
      </FilterField>
      <Button onClick={onReset}>重置</Button>
    </FilterBar>
  );
}
