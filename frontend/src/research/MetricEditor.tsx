import { Button, Input, InputNumber, Select, Space, Table, Tag } from "antd";
import type { Metric } from "./types";

/** 指标录入使用独立字段。FINAL 无横轴坐标，STEP/EPOCH 必须保存实际步数。 */
export default function MetricEditor({
  values,
  onChange,
}: {
  values: Metric[];
  onChange: (values: Metric[]) => void;
}) {
  const change = (index: number, value: Partial<Metric>) =>
    onChange(values.map((m, i) => (i === index ? { ...m, ...value } : m)));
  return (
    <>
      <Space wrap style={{ marginBottom: 12 }}>
        <Button
          onClick={() =>
            onChange([
              ...values,
              { name: "", unit: "", direction: "HIGHER", axis: "FINAL", step: null, value: 0 },
            ])
          }
        >
          添加指标
        </Button>
        <Tag>{values.length} 个数据点</Tag>
      </Space>
      <Table
        size="small"
        pagination={{ pageSize: 8 }}
        rowKey="index"
        dataSource={values.map((m, i) => ({ ...m, index: i }))}
        scroll={{ x: 830 }}
        columns={[
          {
            title: "指标名称",
            dataIndex: "name",
            render: (_, m) => (
              <Input
                aria-label={`指标名称 ${m.index + 1}`}
                value={m.name}
                onChange={(e) => change(m.index, { name: e.target.value })}
                placeholder="Accuracy"
              />
            ),
          },
          {
            title: "单位",
            render: (_, m) => (
              <Input
                value={m.unit}
                aria-label={`指标单位 ${m.index + 1}`}
                onChange={(e) => change(m.index, { unit: e.target.value })}
                placeholder="%"
              />
            ),
          },
          {
            title: "优劣方向",
            render: (_, m) => (
              <Select
                value={m.direction}
                style={{ minWidth: 100 }}
                onChange={(direction) => change(m.index, { direction })}
                options={[
                  { value: "HIGHER", label: "越高越好" },
                  { value: "LOWER", label: "越低越好" },
                  { value: "NEUTRAL", label: "仅记录" },
                ]}
              />
            ),
          },
          {
            title: "坐标",
            render: (_, m) => (
              <Select
                value={m.axis}
                style={{ minWidth: 100 }}
                onChange={(axis) => change(m.index, { axis, step: axis === "FINAL" ? null : 0 })}
                options={[
                  { value: "FINAL", label: "最终值" },
                  { value: "STEP", label: "Step" },
                  { value: "EPOCH", label: "Epoch" },
                ]}
              />
            ),
          },
          {
            title: "步数",
            render: (_, m) => (
              <InputNumber
                value={m.step}
                min={0}
                precision={0}
                disabled={m.axis === "FINAL"}
                onChange={(step) => change(m.index, { step })}
              />
            ),
          },
          {
            title: "数值",
            render: (_, m) => (
              <InputNumber
                aria-label={`指标数值 ${m.index + 1}`}
                value={m.value}
                onChange={(value) => change(m.index, { value: value as number })}
              />
            ),
          },
          {
            title: "操作",
            render: (_, m) => (
              <Button
                danger
                type="link"
                onClick={() => onChange(values.filter((_, i) => i !== m.index))}
              >
                移除
              </Button>
            ),
          },
        ]}
      />
    </>
  );
}
