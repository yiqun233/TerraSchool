import { useRef } from "react";
import { newRequestId } from "../../shared/ids";

// 只在当前办理界面内复用结果未知的请求。提交内容改变时生成新编号，成功后结束本次操作。
export function useFinanceRequest() {
  const pending = useRef<{ signature: string; id: string } | undefined>(
    undefined,
  );
  return {
    idFor(...parts: unknown[]) {
      const signature = JSON.stringify(parts);
      if (pending.current?.signature !== signature)
        pending.current = { signature, id: newRequestId() };
      return pending.current.id;
    },
    complete() {
      pending.current = undefined;
    },
  };
}
