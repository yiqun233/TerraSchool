import { useQuery } from "@tanstack/react-query";
import { Select } from "antd";
import { api } from "../../shared/http";
import type { components } from "../../shared/generated/api";

export type CustomerSchool = components["schemas"]["CustomerSchoolOption"];

/**
 * 招生各页共用的学校范围来源：/customers/capabilities 已按账号范围返回学校与能力位。
 * 页面据 capability 决定哪些动作可见，不自行猜测学校列表。
 */
export function useCustomerSchools(onUnauthorized: () => void) {
  const query = useQuery({
    queryKey: ["customer-schools"],
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/admissions/customers/capabilities",
        { signal },
      );
      if (response.status === 401) {
        onUnauthorized();
        throw new Error("登录已失效");
      }
      if (!response.ok || !data)
        throw new Error("无法读取客户权限，请联系管理员。");
      return data.schools ?? [];
    },
  });
  return {
    ...query,
    schools: query.error ? [] : (query.data ?? []),
  };
}

export function CustomerSchoolSelect({
  schools,
  value,
  onChange,
  disabled,
}: {
  schools: CustomerSchool[];
  value: string | undefined;
  onChange: (schoolId: string) => void;
  disabled?: boolean;
}) {
  return (
    <Select
      aria-label="学校"
      style={{ minWidth: 220 }}
      value={value}
      disabled={disabled}
      placeholder="选择学校"
      options={schools.map((school) => ({
        value: school.id!,
        label: school.name ?? "未命名学校",
      }))}
      onChange={onChange}
    />
  );
}
