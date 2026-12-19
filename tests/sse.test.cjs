// 使用项目锁定的 TypeScript 编译器运行解析器测试，不引入额外测试框架。
const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const ts = require("../frontend/node_modules/typescript");
const source = fs.readFileSync(
  require("node:path").join(__dirname, "../frontend/src/tasks/sse.ts"),
  "utf8",
);
const javascript = ts.transpileModule(source, {
  compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ES2022 },
}).outputText;
const api = import("data:text/javascript;base64," + Buffer.from(javascript).toString("base64"));
const bytes = (text) => new TextEncoder().encode(text);
test("UTF-8 汉字、emoji、CRLF 按每一个字节分片，完整事件才派发", async () => {
  const { SseParser } = await api,
    frames = [];
  const parser = new SseParser((frame) => frames.push(frame));
  for (const byte of bytes(
    ": heartbeat\r\nid: 17-0\r\nevent: delta\r\ndata: 中文 ✓ 🚀\r\ndata: 第二行\r\n\r\n",
  ))
    parser.push(Uint8Array.of(byte));
  parser.end();
  assert.deepEqual(frames, [{ id: "17-0", type: "delta", data: "中文 ✓ 🚀\n第二行" }]);
});
test("跨分片 CR、LF 与持久 event id，以及空 id 重置", async () => {
  const { SseParser } = await api,
    frames = [],
    parser = new SseParser((frame) => frames.push(frame));
  parser.push(bytes("id: 1-0\rdata: one\r\rdata: two\n\nid:\ndata: three\n\n"));
  parser.end();
  assert.deepEqual(
    frames.map((f) => [f.id, f.data]),
    [
      ["1-0", "one"],
      ["1-0", "two"],
      ["", "three"],
    ],
  );
});
test("丢弃被网络截断的事件，EOF 不补造事件", async () => {
  const { SseParser } = await api,
    frames = [],
    parser = new SseParser((frame) => frames.push(frame));
  parser.push(bytes("id: 9-0\ndata: 完整\n\nid: 10-0\ndata: 未结束\n"));
  parser.end();
  assert.equal(frames.length, 1);
  assert.equal(frames[0].id, "9-0");
});
test("忽略注释、未知字段及 NUL id，防止超大事件", async () => {
  const { SseParser } = await api,
    frames = [],
    parser = new SseParser((frame) => frames.push(frame));
  parser.push(bytes("id: 1-0\nid: bad\0id\nretry: 1\nevent: progress\n: comment\ndata: x\n\n"));
  assert.equal(frames[0].id, "1-0");
  assert.throws(() => parser.push(bytes("data: " + "a".repeat(1024 * 1024))), /读取限制/);
});
test("事件 ID 使用整数比较，重复、倒序及非法 ID 不重放", async () => {
  const { newerEvent } = await api;
  assert.equal(newerEvent("10-0", "9-0"), true);
  assert.equal(newerEvent("9-0", "10-0"), false);
  assert.equal(newerEvent("10-0", "10-0"), false);
  assert.equal(newerEvent("x-0", undefined), false);
  assert.equal(newerEvent("99999999999999999999-1", "99999999999999999999-0"), true);
});
test("断线只重连 GET，携带游标、去重 delta、接受 reset，Abort 不取消任务", async () => {
  const { followTaskEvents } = await api,
    original = global.fetch,
    requests = [],
    frames = [],
    states = [];
  let done;
  const completed = new Promise((resolve) => (done = resolve));
  const payloads = [
    "id: 1-0\nevent: delta\ndata: 一\n\nid: 2-0\ndata: 截断",
    "id: 1-0\nevent: delta\ndata: 一\n\nid: 2-0\nevent: delta\ndata: 二\n\nid: 2-0\nevent: reset\ndata: 快照\n\nid: 3-0\nevent: status\ndata: 完成\n\n",
  ];
  global.fetch = async (url, options) => {
    requests.push({ url, options });
    return new Response(payloads.shift(), {
      headers: { "Content-Type": "text/event-stream;charset=UTF-8" },
    });
  };
  try {
    const stop = followTaskEvents("fixture", {
      onEvent(frame) {
        frames.push(frame);
        if (frame.data === "完成") {
          done();
          return true;
        }
      },
      onState: (state) => states.push(state),
      onError: (message) => assert.fail(message),
    });
    await Promise.race([
      completed,
      new Promise((_, reject) => setTimeout(() => reject(new Error("重连超时")), 4000).unref()),
    ]);
    stop();
    assert.equal(requests.length, 2);
    assert.equal(requests[1].options.headers["Last-Event-ID"], "1-0");
    assert.deepEqual(
      frames.map((f) => f.data),
      ["一", "二", "快照", "完成"],
    );
    assert.ok(requests.every((r) => !r.options.method || r.options.method === "GET"));
    assert.ok(states.includes("reconnecting"));
  } finally {
    global.fetch = original;
  }
});
