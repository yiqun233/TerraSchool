/**
 * 报表通用：后端统一用 ProblemDetail 返回稳定错误码，detail 通常不存在，
 * 因此已知码在这里翻成可操作的中文，未知码退回调用方给的兜底文案。
 */
const KNOWN_PROBLEMS: Record<string, string> = {
  EXPORT_LIMIT_EXCEEDED: "导出超过 5000 条，请缩小范围后重试。",
  IDEMPOTENCY_MISMATCH: "该请求编号已用于不同的内容，请刷新页面后重试。",
  MONTHLY_REPORT_FINALIZED: "该月报告已经定稿，不能重复定稿。",
  ACCESS_DENIED: "当前账号没有该学校或该动作的权限。",
  INVALID_INPUT: "查询条件不合法，请检查学校、期间或日期范围。",
};

export async function problemText(response: Response, fallback: string) {
  const problem = (await response.json().catch(() => null)) as {
    code?: string;
    detail?: string;
  } | null;
  if (problem?.detail) return problem.detail;
  if (problem?.code && KNOWN_PROBLEMS[problem.code])
    return KNOWN_PROBLEMS[problem.code];
  return fallback;
}
