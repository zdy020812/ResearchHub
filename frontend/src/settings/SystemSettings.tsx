/**
 * 管理员系统配置容器。用标签页组织模型与邮箱配置，并兼容旧入口。
 * 具体表单与保存逻辑在各子组件，增加新配置项时优先沿用这里的页面结构。
 */
import { Tabs, Typography } from "antd";
import { ApiOutlined, MailOutlined } from "@ant-design/icons";
import { useSearchParams } from "react-router-dom";
import ModelManagement from "../ai/ModelManagement";
import MailSettings from "./MailSettings";
const { Title, Text } = Typography;
/**
 * 渲染SystemSettings组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function SystemSettings() {
  const [search, setSearch] = useSearchParams();
  const tab = search.get("tab") === "mail" ? "mail" : "models";
  return (
    <>
      <div className="pageHead">
        <div>
          <div className="eyebrow">SYSTEM SETTINGS</div>
          <Title level={2}>系统配置</Title>
          <Text type="secondary">集中管理模型 API、验证码邮件及其他服务配置</Text>
        </div>
      </div>
      <Tabs
        activeKey={tab}
        onChange={(value) => setSearch({ tab: value })}
        items={[
          {
            key: "models",
            label: (
              <span>
                <ApiOutlined /> 模型 API
              </span>
            ),
            children: <ModelManagement embedded />,
          },
          {
            key: "mail",
            label: (
              <span>
                <MailOutlined /> 邮件发送
              </span>
            ),
            children: <MailSettings />,
          },
        ]}
      />
    </>
  );
}
