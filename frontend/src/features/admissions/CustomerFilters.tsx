import { Button, Select, Space } from "antd";
import { FilterBar, FilterField } from "../../shared/ui/Page";
interface Option {
  id?: string;
  name?: string;
  active?: boolean;
  code?: string;
  level?: number;
}
interface Props {
  visibleChannels?: { items?: Option[]; hasMore?: boolean } | null;
  visibleSourceOptions: Option[];
  showSources: boolean;
  loadingSources: boolean;
  filterChannelId?: string;
  filterSourceCategoryId?: string;
  filterEffectiveConsult?: boolean;
  setFilterChannelId: (value?: string) => void;
  setFilterSourceCategoryId: (value?: string) => void;
  setFilterEffectiveConsult: (value?: boolean) => void;
  onFilter: (shared: boolean) => void;
  onReset: () => void;
  channelPage: number;
  setChannelPage: (page: number) => void;
  locked: boolean;
  poolReadable: boolean;
}
export function CustomerFilters({
  visibleChannels,
  visibleSourceOptions,
  showSources,
  loadingSources,
  filterChannelId,
  filterSourceCategoryId,
  filterEffectiveConsult,
  setFilterChannelId,
  setFilterSourceCategoryId,
  setFilterEffectiveConsult,
  onFilter,
  onReset,
  channelPage,
  setChannelPage,
  locked,
  poolReadable,
}: Props) {
  return (
    <FilterBar>
      {visibleChannels ? (
        <FilterField label="渠道">
          <Select
            aria-label="客户列表渠道筛选"
            allowClear
            showSearch
            optionFilterProp="label"
            placeholder="全部渠道"
            value={filterChannelId}
            style={{ width: 200 }}
            options={(visibleChannels.items ?? [])
              .filter((item) => item.active || item.id === filterChannelId)
              .map((item) => ({ value: item.id, label: item.name }))}
            onChange={(value) => {
              setFilterChannelId(value);
              onFilter(true);
            }}
          />
        </FilterField>
      ) : null}
      <FilterField label="有效咨询">
        <Select
          aria-label="客户列表有效咨询筛选"
          allowClear
          placeholder="有效咨询：全部"
          value={filterEffectiveConsult}
          style={{ width: 180 }}
          options={[
            { value: true, label: "已产生有效咨询" },
            { value: false, label: "尚未有效咨询" },
          ]}
          onChange={(value) => {
            setFilterEffectiveConsult(value);
            onFilter(false);
          }}
        />
      </FilterField>
      {showSources ? (
        <FilterField label="来源">
          <Select
            aria-label="客户列表来源筛选"
            allowClear
            showSearch
            optionFilterProp="label"
            placeholder="全部来源"
            value={filterSourceCategoryId}
            loading={loadingSources}
            style={{ width: 220 }}
            options={visibleSourceOptions.map((item) => ({
              value: item.id,
              label: `${"　".repeat(Math.max(0, (item.level ?? 1) - 1))}${item.name}（${item.code}）`,
            }))}
            onChange={(value) => {
              setFilterSourceCategoryId(value);
              onFilter(true);
            }}
          />
        </FilterField>
      ) : null}
      {visibleChannels && (channelPage > 0 || visibleChannels.hasMore) ? (
        <Space>
          <Button
            disabled={channelPage === 0 || locked}
            onClick={() => setChannelPage(channelPage - 1)}
          >
            上一组渠道
          </Button>
          <Button
            disabled={!visibleChannels.hasMore || locked}
            onClick={() => setChannelPage(channelPage + 1)}
          >
            下一组渠道
          </Button>
        </Space>
      ) : null}
      {(filterChannelId ||
        filterSourceCategoryId ||
        filterEffectiveConsult !== undefined) && (
        <Button onClick={onReset}>清除筛选</Button>
      )}
      {poolReadable && (
        <small>
          渠道和来源同时筛选本人客户与学校公海，有效咨询仅筛选本人客户。
        </small>
      )}
    </FilterBar>
  );
}
