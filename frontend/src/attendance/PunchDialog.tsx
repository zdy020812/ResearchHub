/**
 * 一次签到或签退的确认弹窗。打开后获取设备定位，记录授权选择，再提交预期版本/时段和幂等键。
 * 定位不可用可以填写原因继续；失败重试需保留同一次提交意图，防止重复事件。
 */
import { useEffect, useRef, useState } from "react";
import { Alert, Button, Checkbox, Input, Modal, Space, Spin, Typography, message } from "antd";
import { api, ApiError } from "../api";
import LocationDetails from "./LocationDetails";
import type { Attendance, Punch, PunchLocation } from "./types";

/**
 * 渲染PunchDialog组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function PunchDialog({
  data,
  onClose,
  onSaved,
}: {
  data: Attendance | null;
  onClose: () => void;
  onSaved: (value?: Attendance) => void;
}) {
  const [location, setLocation] = useState<PunchLocation>(),
    [reason, setReason] = useState(""),
    [consent, setConsent] = useState(false),
    [locating, setLocating] = useState(false),
    [saving, setSaving] = useState(false),
    [error, setError] = useState("");
  const locationRequest = useRef(0),
    busy = useRef(false),
    pending = useRef<{ key: string; body: Punch }>();
  const action = data?.expectedAction === "OUT" ? "签退" : "签到";
  /**
   * 请求本次设备定位，将权限拒绝/超时等转成可说明的失败状态。
   */
  function locate() {
    if (pending.current) return;
    const request = ++locationRequest.current;
    setLocating(true);
    setLocation(undefined);
    setError("");
    const failed = (code: string) => {
      if (request !== locationRequest.current) return;
      setLocation({ status: "UNAVAILABLE", failureCode: code });
      setLocating(false);
    };
    if (!window.isSecureContext) {
      failed("INSECURE_CONTEXT");
      return;
    }
    if (!navigator.geolocation) {
      failed("UNSUPPORTED");
      return;
    }
    navigator.geolocation.getCurrentPosition(
      (position) => {
        if (request !== locationRequest.current) return;
        setLocation({
          status: "AVAILABLE",
          latitude: position.coords.latitude,
          longitude: position.coords.longitude,
          accuracyM: position.coords.accuracy,
          capturedAt: new Date(position.timestamp).toISOString(),
        });
        setLocating(false);
      },
      (failure) =>
        failed(
          failure.code === 1
            ? "PERMISSION_DENIED"
            : failure.code === 3
              ? "TIMEOUT"
              : "POSITION_UNAVAILABLE",
        ),
      { enableHighAccuracy: true, maximumAge: 0, timeout: 15000 },
    );
  }
  useEffect(() => {
    if (data) {
      setReason("");
      setConsent(false);
      setError("");
      pending.current = undefined;
      locate();
    }
    return () => {
      locationRequest.current++;
    };
  }, [data]);
  /**
   * 提交当前表单，避免重复操作并处理服务端错误。
   */
  async function submit() {
    if (!data || busy.current || !location || !consent) return;
    if (location.status === "UNAVAILABLE" && !reason.trim()) {
      message.warning("请填写定位失败原因");
      return;
    }
    if (!pending.current)
      pending.current = {
        key: crypto.randomUUID(),
        body: {
          action: data.expectedAction,
          expectedVersion: data.version,
          expectedSessionId: data.activeSession?.id || null,
          location: {
            ...location,
            ...(location.status === "UNAVAILABLE" ? { reason: reason.trim() } : {}),
          },
          locationConsent: true,
        },
      };
    busy.current = true;
    setSaving(true);
    setError("");
    try {
      const result = await api<Attendance>("/attendance/punch", {
        method: "POST",
        headers: { "Idempotency-Key": pending.current.key },
        body: JSON.stringify(pending.current.body),
      });
      pending.current = undefined;
      message.success(`${action}成功`);
      onSaved(result);
      onClose();
    } catch (e) {
      const failure = e as ApiError;
      setError(failure.message);
      if (failure.status === 409) {
        pending.current = undefined;
        onSaved();
        onClose();
      } else if (failure.status > 0 && failure.status < 500) {
        pending.current = undefined;
      }
    } finally {
      busy.current = false;
      setSaving(false);
    }
  }
  const ready =
    !!location && consent && !locating && (location.status === "AVAILABLE" || !!reason.trim());
  return (
    <Modal
      open={!!data}
      title={`确认${action}`}
      onCancel={() => {
        if (!saving) {
          pending.current = undefined;
          onClose();
        }
      }}
      okText={pending.current && error ? "安全重试本次打卡" : `确认${action}`}
      cancelText="返回"
      confirmLoading={saving}
      okButtonProps={{ disabled: !ready }}
      onOk={submit}
      maskClosable={false}
    >
      <Typography.Paragraph>
        {action === "签到"
          ? "签到后此段时间开始累计，下一次只能签退。"
          : "签退将结束当前时段，之后可以再次签到。"}
        准确时间以服务器实际受理为准。
      </Typography.Paragraph>
      {locating ? (
        <div className="attendanceLocating">
          <Spin />
          <span>正在获取本次定位，请在浏览器提示中授权…</span>
        </div>
      ) : (
        location && <LocationDetails location={location} />
      )}
      {location?.status === "UNAVAILABLE" && (
        <>
          <Alert
            type="warning"
            showIcon
            message="定位失败也可以打卡，请如实注明原因"
            description="可以在网址旁的权限设置中允许定位后重试；若仍不可用，管理员会看到“未获得定位”和你填写的原因。"
          />
          <Input.TextArea
            aria-label="定位失败原因"
            value={reason}
            disabled={!!pending.current}
            onChange={(e) => setReason(e.target.value)}
            maxLength={160}
            showCount
            rows={3}
            placeholder="例如：设备已开启定位，但室内无法获得位置"
          />
        </>
      )}
      <Space wrap style={{ margin: "14px 0" }}>
        <Button disabled={locating || saving || !!pending.current} onClick={locate}>
          重新获取定位
        </Button>
        {pending.current && error && (
          <Button
            disabled={saving}
            onClick={() => {
              pending.current = undefined;
              onSaved();
              onClose();
            }}
          >
            刷新打卡状态
          </Button>
        )}
      </Space>
      <Checkbox
        checked={consent}
        disabled={!!pending.current}
        onChange={(e) => setConsent(e.target.checked)}
      >
        我同意记录此次定位或定位失败原因，供本人及管理员查看
      </Checkbox>
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          description={
            pending.current
              ? "提交结果尚未确认。可安全重试同一次打卡，或刷新状态查看是否已经受理。"
              : undefined
          }
          style={{ marginTop: 16 }}
        />
      )}
    </Modal>
  );
}
