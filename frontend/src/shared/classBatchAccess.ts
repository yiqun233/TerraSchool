// 批次列表和明细均需报名查看。按班收费还会把收款分配到对应报名。
export function classBatchAccess(actions: readonly string[] = []) {
  const readable = actions.includes("ENROLLMENT_READ");
  const create = actions.includes("ENROLLMENT_MAINTAIN");
  const collect =
    readable &&
    actions.includes("FUNDS_RECEIPT") &&
    actions.includes("FUNDS_ALLOCATE");
  return { readable, create, collect };
}

export function classBatchMode(
  actions: readonly string[] | undefined,
  search: string,
) {
  const access = classBatchAccess(actions);
  const canCreate = !actions || access.create;
  const canCollect = !actions || access.collect;
  const collectMode =
    canCollect &&
    (new URLSearchParams(search).get("intent") === "collect" || !canCreate);
  return {
    canCreate,
    canCollect,
    collectMode,
    title: collectMode ? "按班逐条收费" : "按班报名",
    readable: !actions || access.readable,
  };
}
