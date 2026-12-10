import { useQuery } from "@tanstack/react-query";
import { api } from "../../shared/http";

export const PAYMENT_METHODS = [
  { value: "CASH", label: "现金" },
  { value: "BANK", label: "银行转账" },
  { value: "OTHER", label: "其他" },
];

export const AMOUNT_TYPES = [
  { value: "UNSPECIFIED", label: "预收或历史收款" },
  { value: "DEPOSIT", label: "定金" },
  { value: "TUITION", label: "学费" },
];

/** 用字典覆盖稳定业务代码名称；只有允许扩展的目录才把新增代码暴露为表单选项。 */
export function useSchoolDictionaryLabels(
  schoolId: string,
  dictionaryCode: string,
  defaults: { value: string; label: string }[],
  allowExtensions = true,
) {
  const dictionary = useQuery({
    queryKey: ["school-dictionary-labels", schoolId, dictionaryCode],
    enabled: !!schoolId,
    retry: false,
    queryFn: async ({ signal }) => {
      const { data, response } = await api.GET(
        "/api/organization/schools/{schoolId}/dictionaries/{dictionaryCode}/items",
        {
          params: {
            path: { schoolId, dictionaryCode },
            query: { includeInactive: true },
          },
          signal,
        },
      );
      if (!response.ok) throw new Error("无法读取字典显示名称");
      return data ?? [];
    },
  });
  const configured = new Map(
    (dictionary.data ?? []).map((item) => [item.itemCode ?? "", item]),
  );
  const allOptionsByCode = new Map(
    defaults.map((fallback) => [
      fallback.value,
      {
        value: fallback.value,
        label: configured.get(fallback.value)?.label ?? fallback.label,
      },
    ]),
  );
  for (const item of dictionary.data ?? []) {
    if (allowExtensions && item.itemCode && item.label)
      allOptionsByCode.set(item.itemCode, {
        value: item.itemCode,
        label: item.label,
      });
  }
  const allOptions = [...allOptionsByCode.values()];
  const options = allOptions.filter(
    (option) => configured.get(option.value)?.active !== false,
  );
  const fallbackLabels = new Map(
    defaults.map(({ value, label }) => [value, label]),
  );
  return {
    options,
    allOptions,
    loading: dictionary.isLoading,
    failed: dictionary.isError,
    label: (code?: string | null) =>
      code
        ? (configured.get(code)?.label ?? fallbackLabels.get(code) ?? code)
        : "—",
  };
}
