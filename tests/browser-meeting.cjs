/** 群主全体提及与真实浏览器会议纪要验收：使用合成测试语音、隔离账号及原有 AI 模型配置。 */
const { chromium } = require("../frontend/node_modules/playwright");
const assert = require("node:assert/strict");
const { execFileSync } = require("node:child_process");
const path = require("node:path");
const base = process.env.IM_FRONTEND;
const backend = process.env.IM_BACKEND;
const suffix = process.env.IM_SUFFIX;
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
async function until(fn, timeout = 12000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    if (await fn()) return;
    await sleep(200);
  }
  throw new Error("等待会议状态超时");
}

(async () => {
  // 用系统合成的中文语音代替真实用户麦克风，确认语音识别和模型总结链路实际工作。
  const audio = path.join(process.env.IM_TEMP, "meeting.wav");
  const aiff = path.join(process.env.IM_TEMP, "meeting.aiff");
  execFileSync("say", [
    "-v",
    "Ting-Ting",
    "-o",
    aiff,
    "今天的实验会议，我们决定下周三完成数据清洗，王同学负责整理结果。",
  ]);
  execFileSync("afconvert", ["-f", "WAVE", "-d", "LEI16@16000", aiff, audio]);
  const browser = await chromium.launch({
    channel: "chrome",
    headless: true,
    args: [
      "--use-fake-device-for-media-stream",
      "--use-fake-ui-for-media-stream",
      "--autoplay-policy=no-user-gesture-required",
      "--use-file-for-fake-audio-capture=" + audio,
    ],
  });

  async function login(role) {
    const page = await browser.newPage({
      viewport: { width: 1440, height: 1000 },
      permissions: ["microphone", "camera"],
    });
    page.setDefaultTimeout(15000);
    await page.goto(base + "/login");
    await page.getByPlaceholder("name@lab.edu").fill(process.env["IM_" + role.toUpperCase()]);
    await page.getByPlaceholder("请输入密码", { exact: true }).fill(process.env.IM_PASSWORD);
    await page.getByRole("button", { name: "进入工作台" }).click();
    await page.waitForURL("**/dashboard");
    return page;
  }

  async function api(page, route, method = "GET", data) {
    const csrf = (await page.context().cookies()).find((c) => c.name === "rh_csrf").value;
    return page.request.fetch(backend + "/api" + route, {
      method,
      headers: { Origin: base, "X-CSRF-Token": csrf, "Idempotency-Key": crypto.randomUUID() },
      ...(data !== undefined ? { data } : {}),
    });
  }
  async function ok(page, route, method = "GET", data) {
    const result = await api(page, route, method, data);
    assert(result.ok(), result.status() + " " + (await result.text()));
    return result.json();
  }
  async function active(page, conversationId) {
    const data = await ok(page, "/im/calls/sync?clientId=meeting-test-observer");
    return data.calls.find((item) => item.conversationId === conversationId);
  }

  try {
    const a = await login("alice");
    const b = await login("bob");
    const c = await login("admin");
    const aid = (await ok(a, "/me")).id;
    const bid = (await ok(b, "/me")).id;
    const cid = (await ok(c, "/me")).id;
    for (const [page, id] of [
      [b, bid],
      [c, cid],
    ]) {
      const friend = await ok(a, "/im/friends/" + id + "/request", "POST", { message: "会议验收" });
      await ok(page, "/im/friends/" + aid + "/respond", "POST", {
        accept: true,
        revision: friend.revision,
      });
    }
    const group = await ok(a, "/im/groups", "POST", {
      clientKey: crypto.randomUUID(),
      name: "纪要验收群 " + suffix,
      remark: "",
      memberIds: [bid, cid],
    });
    const groupId = group.id;
    const groupPath = "/im/conversations/" + groupId;
    await a.goto(base + "/messages?group=" + groupId);
    await b.goto(base + "/messages?group=" + groupId);
    const ownerEditor = a.getByLabel("消息正文");
    const memberEditor = b.getByLabel("消息正文");
    await memberEditor.fill("@");
    await b.getByRole("option", { name: new RegExp("IM alice " + suffix) }).waitFor();
    assert.equal(await b.getByRole("option", { name: /全体成员/ }).count(), 0);
    await memberEditor.fill("");
    const allText = "@全体成员";
    const allPayload = {
      clientKey: crypto.randomUUID(),
      kind: "TEXT",
      body: allText,
      mentions: [{ userId: 0, start: 0, end: allText.length }],
    };
    assert.equal((await api(b, groupPath + "/messages", "POST", allPayload)).status(), 403);
    await b.goto(base + "/dashboard");
    await ownerEditor.fill("@");
    await a.getByRole("option", { name: /全体成员/ }).click();
    await ownerEditor.press("Enter");
    for (const page of [b, c]) {
      await until(async () => (await ok(page, "/im/badge")).mentions === 1);
      await page.locator(".imMentionNotification").waitFor();
    }
    const allMessage = (await ok(a, groupPath + "/messages")).find((m) => m.text === allText);
    assert.deepEqual(allMessage.mentions, [{ userId: 0, start: 0, end: allText.length }]);
    assert.equal((await ok(a, "/im/badge")).mentions, 0);
    await b.goto(base + "/messages?group=" + groupId);
    await until(async () => (await ok(b, "/im/badge")).mentions === 0);
    console.log("PASS 群主专属全体提及、普通成员越权拒绝及指定成员提醒");

    // 发起群视频通话，只邀请 Bob，其他群成员不能访问本次纪要。
    await a.getByRole("button", { name: "群视频通话" }).click();
    const picker = a.getByRole("dialog", { name: "选择群视频通话成员" });
    await picker.getByRole("checkbox", { name: "IM bob " + suffix }).check();
    await picker.getByRole("button", { name: /发起通话/ }).click();
    await b
      .getByRole("dialog", { name: "群视频通话邀请" })
      .getByRole("button", { name: "视频接听" })
      .click();
    await until(async () => (await active(a, groupId))?.participants.length === 2);
    const call = await active(a, groupId);
    const callId = call.id;
    const minutesPath = "/im/calls/" + callId + "/minutes";
    await a.getByRole("button", { name: "开始 AI 纪要" }).click();
    await a
      .getByRole("dialog")
      .filter({ hasText: "开启 AI 会议纪要？" })
      .getByRole("button", { name: "开始纪要" })
      .click();
    await b.getByRole("button", { name: "允许记录本人语音" }).click();
    await until(async () => (await active(b, groupId))?.minutes?.myConsent === true);
    const guest = await active(b, groupId);
    assert.equal(
      (
        await api(b, minutesPath + "/control", "POST", {
          action: "PAUSE",
          clientId: guest.myClient,
        })
      ).status(),
      403,
    );
    assert.equal((await api(c, minutesPath)).status(), 404);
    await b.getByText("本人语音记录中", { exact: true }).waitFor();
    const startedObserving = Date.now();
    await until(async () => (await ok(a, minutesPath)).progress.DONE >= 2, 85000);
    let detail = await ok(a, minutesPath);
    console.log("双人首批转写等待（秒）：", ((Date.now() - startedObserving) / 1000).toFixed(1));
    assert(detail.transcript.length > 0, "实际音频没有产生转写");
    assert(
      detail.transcript.every((line) => !/[會議實驗數據負責為麼飛機幹]/.test(line.text)),
      "转写中仍存在繁体中文",
    );
    assert(detail.transcript.some((line) => line.userId === aid));
    assert(detail.transcript.some((line) => line.userId === bid));
    await a.getByRole("button", { name: "暂停纪要" }).click();
    await until(async () => (await active(b, groupId))?.minutes?.state === "PAUSED");
    detail = await ok(a, minutesPath);
    assert.equal(detail.segments.length, 1);
    assert(detail.segments[0].endedMs > detail.segments[0].startedMs);
    await sleep(1200);
    await a.getByRole("button", { name: "继续纪要" }).click();
    await until(async () => (await active(b, groupId))?.minutes?.state === "RECORDING");
    await until(async () => (await ok(a, minutesPath)).segments.length === 2);
    detail = await ok(a, minutesPath);
    assert(detail.segments[1].startedMs > detail.segments[0].endedMs);
    await sleep(5000);
    await a
      .getByRole("dialog", { name: "群视频通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => (await active(b, groupId))?.minutes?.state === "PAUSED");
    await b
      .getByRole("dialog", { name: "群视频通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => {
      const state = (await ok(a, minutesPath)).state;
      return state === "READY" || state === "FAILED";
    }, 120000);
    detail = await ok(a, minutesPath);
    assert.equal(detail.state, "READY", detail.error);
    assert(detail.summary?.trim(), "未生成 AI 会议总结");
    assert(!/[會議實驗數據負責為麼飛機幹]/.test(detail.summary), "会议总结中仍存在繁体中文");
    assert(detail.transcript.some((line) => line.text.includes("数据")));
    assert.equal(detail.segments.length, 2);
    assert((await ok(b, minutesPath)).summary === detail.summary);
    assert.equal((await api(c, minutesPath)).status(), 404);
    await until(async () =>
      (await ok(a, groupPath + "/messages")).some(
        (m) => m.call?.id === callId && m.call.hasMinutes,
      ),
    );
    await a.getByRole("button", { name: "查看会议纪要" }).click();
    const dialog = a.getByRole("dialog", { name: "AI 会议纪要" });
    await dialog.getByText("AI 会议总结", { exact: true }).waitFor();
    await dialog.getByRole("button", { name: "下载 Markdown" }).waitFor();
    console.log(
      "PASS 群视频真实录音、双人语音识别、主持人暂停和继续、结束后调用原有 AI 模型总结、时间线和历史纪要权限",
    );
    console.log(
      "合成语音识别条目：",
      detail.transcript.length,
      "总结字符数：",
      detail.summary.length,
    );
  } finally {
    await browser.close();
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
