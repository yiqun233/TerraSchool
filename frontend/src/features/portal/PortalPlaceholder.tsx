import { Result } from "antd";

/** 学员/家长门户的占位页：路由与导航先预留，门户功能由后续批次实现。 */
export function PortalPlaceholder() {
  return (
    <Result
      status="info"
      title="学员门户即将开放"
      subTitle="课堂内容、作业与反馈后续会在门户内按学员范围展示。"
    />
  );
}
