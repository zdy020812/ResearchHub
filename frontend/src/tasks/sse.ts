/**
 * SSE 流解析与重连工具。处理事件边界、多行data、UTF-8分片和事件游标，避免网络分片恰好切开字符时丢内容。
 * AbortSignal 终止本地读取；事件序号决定新旧，重连后不重复应用旧更新。
 */
export type SseFrame = { id?: string; type: string; data: string };
// read() 的边界可以落在 UTF-8 字符、CRLF 或事件中间；只派发完整空行结尾的事件。
export class SseParser {
  private decoder = new TextDecoder();
  private buffer = "";
  private data: string[] = [];
  private type = "";
  private id: string | undefined;
  private size = 0;
  constructor(private emit: (frame: SseFrame) => void) {}
  // stream:true保留末尾未解完的UTF-8字节，下一块到达后再组成完整字符。
  push(bytes: Uint8Array) {
    this.text(this.decoder.decode(bytes, { stream: true }));
  }
  end() {
    this.text(this.decoder.decode(), true);
    this.buffer = "";
    this.data = [];
  }
  private text(chunk: string, final = false) {
    this.buffer += chunk;
    if (this.buffer.length > 1024 * 1024) throw new Error("实时事件超过读取限制");
    let offset = 0;
    for (let index = 0; index < this.buffer.length; index++) {
      const char = this.buffer[index];
      if (char !== "\r" && char !== "\n") continue;
      if (char === "\r" && index + 1 === this.buffer.length && !final) break;
      this.line(this.buffer.slice(offset, index));
      if (char === "\r" && this.buffer[index + 1] === "\n") index++;
      offset = index + 1;
    }
    this.buffer = this.buffer.slice(offset);
  }
  private line(line: string) {
    // SSE以空行结束一帧；一帧可以包含多行data，不能把read()的一块当作一帧。
    if (!line) {
      if (this.data.length)
        this.emit({ id: this.id, type: this.type || "message", data: this.data.join("\n") });
      this.data = [];
      this.type = "";
      this.size = 0;
      return;
    }
    if (line.startsWith(":")) return;
    const colon = line.indexOf(":");
    const field = colon < 0 ? line : line.slice(0, colon);
    let value = colon < 0 ? "" : line.slice(colon + 1);
    if (value.startsWith(" ")) value = value.slice(1);
    if (field === "data") {
      this.size += value.length;
      if (this.size > 1024 * 1024) throw new Error("实时事件超过读取限制");
      this.data.push(value);
    } else if (field === "event") this.type = value;
    else if (field === "id" && !value.includes("\0")) this.id = value;
  }
}
/**
 * 按事件序号判断更新是否比当前记录更新。
 */
export function newerEvent(id: string, previous: string | undefined) {
  if (!/^[0-9]+-[0-9]+$/.test(id)) return false;
  if (!previous) return true;
  const a = id.split("-").map(BigInt),
    b = previous.split("-").map(BigInt);
  return a[0] > b[0] || (a[0] === b[0] && a[1] > b[1]);
}
export type StreamState = "connecting" | "live" | "reconnecting" | "closed";
/**
 * 持续读取SSE并处理重连、序号及终止信号。
 */
export function followTaskEvents(
  id: string,
  handlers: {
    onEvent: (frame: SseFrame) => boolean | void;
    onState: (state: StreamState) => void;
    onError: (message: string) => void;
  },
) {
  const controller = new AbortController();
  let last: string | undefined,
    finished = false;
  const delay = (ms: number) =>
    new Promise<void>((resolve) => {
      const complete = () => {
        clearTimeout(timer);
        controller.signal.removeEventListener("abort", complete);
        resolve();
      };
      const timer = setTimeout(complete, ms);
      controller.signal.addEventListener("abort", complete, { once: true });
    });
  void (async () => {
    let retry = 500;
    while (!controller.signal.aborted && !finished) {
      handlers.onState(last ? "reconnecting" : "connecting");
      try {
        const response = await fetch(`/api/ai/tasks/${id}/events`, {
          credentials: "same-origin",
          signal: controller.signal,
          headers: { Accept: "text/event-stream", ...(last ? { "Last-Event-ID": last } : {}) },
        });
        if (!response.ok) {
          if (response.status === 401) window.dispatchEvent(new Event("auth-expired"));
          if ([400, 401, 403, 404, 410].includes(response.status)) {
            finished = true;
            handlers.onError("实时连接已关闭，请检查登录状态或任务权限");
            break;
          }
          throw new Error("实时连接暂不可用，正在重连");
        }
        if (!response.body || !response.headers.get("Content-Type")?.includes("text/event-stream"))
          throw new Error("实时连接返回格式异常");
        handlers.onState("live");
        retry = 500;
        // 重连会带Last-Event-ID；仍需在客户端丢弃已应用的旧序号。
        const parser = new SseParser((frame) => {
          if (frame.id && frame.type !== "reset" && !newerEvent(frame.id, last)) return;
          if (handlers.onEvent(frame)) {
            finished = true;
            controller.abort();
          }
          if (frame.id) last = frame.id;
        });
        const reader = response.body.getReader();
        try {
          while (!finished && !controller.signal.aborted) {
            const chunk = await reader.read();
            if (chunk.done) break;
            parser.push(chunk.value);
          }
          parser.end();
        } finally {
          await reader.cancel().catch(() => {});
          reader.releaseLock();
        }
      } catch (error) {
        if (!controller.signal.aborted && !finished)
          handlers.onError((error as Error).message || "实时连接中断");
      }
      if (!controller.signal.aborted && !finished) {
        handlers.onState("reconnecting");
        await delay(retry);
        retry = Math.min(5000, retry * 2);
      }
    }
    if (finished) handlers.onState("closed");
  })();
  // 断开浏览器读取只停止订阅；取消后台任务始终使用单独的 POST。
  return () => controller.abort();
}
