export type User = {
  id: number;
  email: string;
  nickname: string;
  avatar: string | null;
  role: "USER" | "ADMIN";
  hasPassword: boolean;
};
export type AdminUser = Pick<
  User,
  "id" | "email" | "nickname" | "avatar" | "role"
> & { status: "ENABLED" | "DISABLED" };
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
function csrf() {
  return (
    document.cookie
      .split("; ")
      .find((v) => v.startsWith("rh_csrf="))
      ?.split("=")[1] ?? ""
  );
}
export async function api<T>(
  path: string,
  options: RequestInit = {},
): Promise<T> {
  if (options.method && !["GET", "HEAD"].includes(options.method) && !csrf())
    await api("/auth/csrf");
  const res = await fetch("/api" + path, {
    credentials: "same-origin",
    ...options,
    headers: {
      ...(options.body instanceof FormData
        ? {}
        : { "Content-Type": "application/json" }),
      ...(options.method && options.method !== "GET"
        ? { "X-CSRF-Token": csrf() }
        : {}),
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
