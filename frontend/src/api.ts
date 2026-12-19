/**
 * 所有页面共用的 HTTP 请求封装。写请求按需获取 CSRF Cookie，再带 X-CSRF-Token；FormData 交给浏览器生成 multipart 边界。
 * 401 会广播 auth-expired，让应用退回登录态；网络失败与服务端业务失败转换为统一 ApiError。
 */
export type User = {
  id: number;
  email: string;
  nickname: string;
  avatar: string | null;
  role: "USER" | "ADMIN";
  hasPassword: boolean;
};
export type AdminUser = Pick<User, "id" | "email" | "nickname" | "avatar" | "role"> & {
  status: "ENABLED" | "DISABLED";
};
/**
 * 优先使用昵称，未设置时回退到邮箱。
 */
export function displayName(user: Pick<User, "nickname" | "email">): string {
  return user.nickname?.trim() || user.email;
}
export class ApiError extends Error {
  constructor(
    message: string,
    public status: number,
  ) {
    super(message);
  }
}
/**
 * 从可读Cookie中取CSRF值，写请求把它放进请求头。
 */
function csrf() {
  return (
    document.cookie
      .split("; ")
      .find((v) => v.startsWith("rh_csrf="))
      ?.split("=")[1] ?? ""
  );
}
/**
 * 统一发送HTTP请求，解析业务错误并处理会话失效。
 */
export async function api<T>(path: string, options: RequestInit = {}): Promise<T> {
  if (options.method && !["GET", "HEAD"].includes(options.method) && !csrf())
    await api("/auth/csrf");
  // Cookie随同源请求自动携带；写请求还要带CSRF头，两者共同经过服务端校验。
  const res = await fetch("/api" + path, {
    credentials: "same-origin",
    ...options,
    headers: {
      // 上传文件时不能指定JSON类型，multipart的boundary必须由浏览器生成。
      ...(options.body instanceof FormData ? {} : { "Content-Type": "application/json" }),
      ...(options.method && options.method !== "GET" ? { "X-CSRF-Token": csrf() } : {}),
      ...options.headers,
    },
  }).catch(() => {
    throw new ApiError("网络连接失败，请确认服务已启动", 0);
  });
  if (!res.ok) {
    let message = "请求失败，请稍后再试";
    try {
      message = (await res.json()).message || message;
    } catch {}
    if (res.status === 401) window.dispatchEvent(new Event("auth-expired"));
    throw new ApiError(message, res.status);
  }
  return res.json() as Promise<T>;
}
