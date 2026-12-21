/** 三阶段端到端验收：真实浏览器 Cookie、WebSocket、消息和权限。 */
const { chromium } = require("../frontend/node_modules/playwright");
const assert = require("node:assert/strict");
const base = process.env.IM_FRONTEND;
const backend = process.env.IM_BACKEND;
const suffix = process.env.IM_SUFFIX;
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
async function until(fn, timeout = 6000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    if (await fn()) return;
    await sleep(100);
  }
  throw new Error("等待即时通讯状态超时");
}

(async () => {
  const browser = await chromium.launch({
    channel: "chrome",
    headless: true,
    args: [
      "--use-fake-device-for-media-stream",
      "--use-fake-ui-for-media-stream",
      "--autoplay-policy=no-user-gesture-required",
    ],
  });
  const sockets = new Map();
  async function login(role) {
    const page = await browser.newPage({
      viewport: { width: 1440, height: 1000 },
      permissions: ["microphone", "camera"],
    });
    page.setDefaultTimeout(10000);
    await page.addInitScript(() => {
      // 验收检查实际 WebRTC 入站音频 RTP 数据，而非仅依赖界面文案。
      const NativePeerConnection = window.RTCPeerConnection;
      window.voiceTestPeers = [];
      window.RTCPeerConnection = class extends NativePeerConnection {
        constructor(...args) {
          super(...args);
          window.voiceTestPeers.push(this);
        }
      };
      // 无头浏览器无法操作系统共享选择器，使用动态 Canvas 模拟选中的桌面。
      // 业务代码仍调用原生 getDisplayMedia；测试画面通过真实 WebRTC 视频通道传输。
      navigator.mediaDevices.getDisplayMedia = async () => {
        const canvas = document.createElement("canvas");
        canvas.width = 960;
        canvas.height = 540;
        const context = canvas.getContext("2d");
        const stream = canvas.captureStream(15);
        const track = stream.getVideoTracks()[0];
        window.testScreenTrack = track;
        let frame = 0;
        const timer = setInterval(() => {
          if (track.readyState === "ended") {
            clearInterval(timer);
            return;
          }
          context.fillStyle = frame++ % 2 ? "#234a80" : "#d9ebff";
          context.fillRect(0, 0, 960, 540);
        }, 70);
        return stream;
      };
      const Native = window.WebSocket;
      window.WebSocket = class extends Native {
        constructor(url, ...args) {
          super(url, ...args);
          if (String(url).endsWith("/api/im/socket")) window.imTestSocket = this;
        }
      };
    });
    sockets.set(page, []);
    page.on("websocket", (ws) => {
      if (ws.url().endsWith("/api/im/socket")) {
        ws.on("framereceived", ({ payload }) => sockets.get(page).push(JSON.parse(payload).type));
      }
    });
    await page.goto(base + "/login");
    await page.getByPlaceholder("name@lab.edu").fill(process.env["IM_" + role.toUpperCase()]);
    await page.getByPlaceholder("请输入密码", { exact: true }).fill(process.env.IM_PASSWORD);
    await page.getByRole("button", { name: "进入工作台" }).click();
    await page.waitForURL("**/dashboard");
    await until(() => sockets.get(page).includes("ready"), 12000);
    return page;
  }
  async function api(page, path, method = "GET", data, multipart) {
    const csrf = (await page.context().cookies()).find((c) => c.name === "rh_csrf").value;
    return page.request.fetch(backend + "/api" + path, {
      method,
      headers: { Origin: base, "X-CSRF-Token": csrf, "Idempotency-Key": crypto.randomUUID() },
      ...(data !== undefined ? { data } : {}),
      ...(multipart ? { multipart } : {}),
    });
  }
  async function ok(page, path, method = "GET", data, multipart) {
    const response = await api(page, path, method, data, multipart);
    assert(response.ok(), response.status() + " " + (await response.text()));
    return response.json();
  }
  async function mediaConnected(page, count) {
    return page.evaluate(async (required) => {
      const peers = window.voiceTestPeers.filter((pc) => pc.connectionState === "connected");
      if (peers.length !== required) return false;
      for (const pc of peers) {
        const stats = await pc.getStats();
        if (
          ![...stats.values()].some(
            (entry) =>
              entry.type === "inbound-rtp" && entry.kind === "audio" && entry.packetsReceived > 0,
          )
        )
          return false;
      }
      return true;
    }, count);
  }
  /** 验证远端解码后的真实画面，而不依赖媒体开启标记。 */
  async function videoReceived(page, kind, count) {
    return page.evaluate(
      ({ kind, count }) => {
        const videos = [...document.querySelectorAll(`video[data-media-kind="${kind}"]`)];
        return (
          videos.filter(
            (video) =>
              !video.getAttribute("aria-label").includes("（我）") &&
              video.readyState >= 2 &&
              video.videoWidth > 0,
          ).length === count
        );
      },
      { kind, count },
    );
  }
  async function activeCall(page, conversation) {
    const view = await ok(page, "/im/calls/sync?clientId=voice-test-observer");
    return view.calls.find((c) => c.conversationId === conversation);
  }
  // 验证文本框、计数以及底部按钮的几何位置，防止嵌套 Modal 在窄屏出现覆盖。
  async function checkFriendRequestLayout(dialog, expectedLength) {
    const field = dialog.getByLabel("好友验证消息");
    const count = dialog.locator(".imFriendRequestCount");
    const footer = dialog.locator(".ant-modal-footer");
    await until(async () => {
      const [inputBox, countBox, footerBox] = await Promise.all([
        field.boundingBox(),
        count.boundingBox(),
        footer.boundingBox(),
      ]);
      return (
        inputBox &&
        countBox &&
        footerBox &&
        countBox.y >= inputBox.y + inputBox.height + 4 &&
        footerBox.y >= countBox.y + countBox.height + 8 &&
        countBox.x + countBox.width <= inputBox.x + inputBox.width + 1
      );
    });
    assert.equal((await count.innerText()).trim(), expectedLength + " / 200");
  }

  try {
    console.log("登录并建立真实 WebSocket");
    const a = await login("alice");
    let b = await login("bob");
    const admin = await login("admin");
    const aid = (await ok(a, "/me")).id;
    const bid = (await ok(b, "/me")).id;
    await a.goto(base + "/messages");
    await b.goto(base + "/messages");
    await a.getByText("实时在线", { exact: true }).waitFor();
    await a.getByRole("button", { name: /添加好友/ }).click();
    const search = a.getByRole("dialog", { name: "搜索实验室成员" });
    await search.getByLabel("搜索成员").fill("IM bob " + suffix);
    await search.locator(".ant-input-search-button").click();
    await search.getByRole("button", { name: /添加好友/ }).click();
    const request = a.getByRole("dialog", { name: /添加好友 ·/ });
    await request.getByLabel("好友验证消息").fill("一起讨论实验");
    await checkFriendRequestLayout(request, "一起讨论实验".length);
    await request.getByRole("button", { name: "发送申请" }).click();
    await until(async () => (await ok(b, "/im/badge")).requests === 1);
    await b.getByRole("tab", { name: /好友申请/ }).click();
    await b.getByRole("button", { name: "接受申请" }).click();
    await until(async () => (await ok(a, "/im/friends/" + bid)).state === "FRIENDS");
    console.log("PASS 好友申请及接受");
    const conversation = (await ok(a, "/im/friends/" + bid)).conversationId;
    const path = "/im/conversations/" + conversation;
    // 个人语音来电从任何页面接听，验证真实双向音频、静音、最小化与挂断。
    console.log("开始个人 WebRTC 语音验收");
    await a.goto(base + "/messages?peer=" + bid);
    await b.goto(base + "/dashboard");
    await a
      .locator(".imChatHead")
      .getByRole("button", { name: /语音通话/ })
      .click();
    const incoming = b.getByRole("dialog", { name: "语音来电" });
    await incoming.waitFor({ timeout: 12000 });
    const call = await activeCall(a, conversation);
    assert(call);
    assert.equal(
      (
        await api(admin, "/im/calls/" + call.id + "/join", "POST", {
          clientId: "unauthorized-test",
        })
      ).status(),
      404,
    );
    await incoming.getByRole("button", { name: /接\s*听/ }).click();
    await until(async () => (await mediaConnected(a, 1)) && (await mediaConnected(b, 1)), 25000);
    const phone = a.getByRole("dialog", { name: "个人语音通话" });
    await phone.getByRole("button", { name: /静\s*音/ }).click();
    assert(
      await a.evaluate(() =>
        window.voiceTestPeers
          .filter((pc) => pc.connectionState === "connected")
          .every((pc) =>
            pc
              .getSenders()
              .filter((sender) => sender.track)
              .every((sender) => !sender.track.enabled),
          ),
      ),
    );
    await phone.getByRole("button", { name: "取消静音" }).click();
    await phone.getByRole("button", { name: "最小化" }).click();
    await a.getByRole("link", { name: "工作台" }).click();
    assert(await mediaConnected(a, 1));
    await a.locator(".imVoiceFloating").click();
    await sleep(1100);
    await b
      .getByRole("dialog", { name: "个人语音通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => !(await activeCall(a, conversation)));
    await until(
      async () =>
        await a.evaluate(() =>
          window.voiceTestPeers.every((pc) => pc.connectionState === "closed"),
        ),
    );
    await phone.waitFor({ state: "hidden" });
    await until(async () => {
      const records = (await ok(a, path + "/messages")).filter(
        (m) => m.kind === "CALL" && m.call.id === call.id,
      );
      return (
        records.length === 1 && records[0].call.connected && records[0].call.durationSeconds >= 1
      );
    });
    // 第二次来电由对方拒绝，验证呼叫状态快速结束。
    await a.goto(base + "/messages?peer=" + bid);
    await a
      .locator(".imChatHead")
      .getByRole("button", { name: /语音通话/ })
      .click();
    await b
      .getByRole("dialog", { name: "语音来电" })
      .getByRole("button", { name: /拒\s*接/ })
      .click();
    await until(async () => !(await activeCall(a, conversation)));
    // 第三次由呼叫方取消，接收者的聊天历史应出现真实未接来电。
    await a
      .locator(".imChatHead")
      .getByRole("button", { name: /语音通话/ })
      .click();
    await b.getByRole("dialog", { name: "语音来电" }).waitFor();
    const missedCall = await activeCall(a, conversation);
    assert(missedCall);
    await a
      .getByRole("dialog", { name: "个人语音通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => {
      const record = (await ok(b, path + "/messages")).find(
        (m) => m.kind === "CALL" && m.call.id === missedCall.id,
      );
      return record?.call.missed && !record.call.connected;
    });
    await b.goto(base + "/messages?peer=" + aid);
    await b.locator(".imCallRecord").filter({ hasText: "未接来电" }).waitFor();
    await b
      .locator(".imCallRecord")
      .getByText(/通话时长/)
      .waitFor();
    await until(async () => (await ok(b, "/im/badge")).unread === 0);
    console.log("PASS 聊天记录持久化通话时长、未接来电和未读提醒");
    console.log("PASS 个人语音真实双向 RTP、全局来电、静音、导航持续通话、挂断与拒接");
    // 私聊视频来电可以仅语音接听，再独立打开摄像头，同时共享屏幕。
    await a
      .locator(".imChatHead")
      .getByRole("button", { name: /视频通话/ })
      .click();
    const videoIncoming = b.getByRole("dialog", { name: "视频来电" });
    await videoIncoming.getByRole("button", { name: "仅语音接听" }).click();
    const videoA = a.getByRole("dialog", { name: "个人视频通话" });
    const videoB = b.getByRole("dialog", { name: "个人视频通话" });
    const videoCall = await activeCall(a, conversation);
    await until(
      async () =>
        (await mediaConnected(a, 1)) &&
        (await mediaConnected(b, 1)) &&
        (await videoReceived(b, "camera", 1)),
      25000,
    );
    assert.equal(
      await videoB.locator('video[data-media-kind="camera"][aria-label*="（我）"]').count(),
      0,
    );
    await videoB.getByRole("button", { name: "开启摄像头" }).click();
    await until(() => videoReceived(a, "camera", 1), 20000);
    await videoA.getByRole("button", { name: "共享屏幕" }).click();
    await until(
      async () => (await videoReceived(b, "screen", 1)) && (await videoReceived(b, "camera", 1)),
      20000,
    );
    assert.equal(
      (
        await api(admin, "/im/calls/" + videoCall.id + "/media", "POST", {
          clientId: "unauthorized-test",
          cameraEnabled: true,
          screenSharing: true,
        })
      ).status(),
      404,
    );
    // 模拟用户从浏览器自身的共享提示栏停止共享，接收端应立即移除共享画面。
    await a.evaluate(() => {
      window.testScreenTrack.stop();
      window.testScreenTrack.dispatchEvent(new Event("ended"));
    });
    await until(
      async () => (await videoReceived(b, "screen", 0)) && (await videoReceived(b, "camera", 1)),
    );
    await videoA.getByRole("button", { name: "关闭摄像头" }).click();
    await until(() => videoReceived(b, "camera", 0));
    assert(await mediaConnected(a, 1));
    await videoA.getByRole("button", { name: "开启摄像头" }).click();
    await until(() => videoReceived(b, "camera", 1), 20000);
    await videoB.getByRole("button", { name: /挂\s*断/ }).click();
    await until(async () => !(await activeCall(a, conversation)));
    await until(async () => {
      const record = (await ok(a, path + "/messages")).find(
        (m) => m.kind === "CALL" && m.call.id === videoCall.id,
      );
      return (
        record?.call.mode === "VIDEO" && record.call.screenShared === true && record.call.connected
      );
    });
    await b
      .locator(".imCallRecord")
      .filter({ hasText: /视频通话.*屏幕共享/ })
      .waitFor();
    await until(async () => (await ok(b, "/im/badge")).unread === 0);
    console.log("PASS 私聊视频、仅语音接听、摄像头切换、独立屏幕 RTP、浏览器停止共享与通话历史");

    // 两个浏览器进入好友会话，通过推送而非网页刷新收到消息和已读回执。
    await a.goto(base + "/messages?peer=" + bid);
    await b.goto(base + "/messages?peer=" + aid);
    await a.getByLabel("消息正文").fill("实验数据已经准备好了");
    const before = sockets.get(b).filter((x) => x === "changed").length;
    await a.getByRole("button", { name: /发\s*送/ }).click();
    await b
      .locator(".imBubble")
      .getByText("实验数据已经准备好了", { exact: true })
      .waitFor({ timeout: 5000 });
    assert(sockets.get(b).filter((x) => x === "changed").length > before);
    await a.getByText("已读", { exact: true }).waitFor({ timeout: 5000 });
    assert.equal((await api(admin, path + "/messages")).status(), 404);
    const readyCount = sockets.get(b).filter((x) => x === "ready").length;
    await b.evaluate(() => window.imTestSocket.close());
    await until(() => sockets.get(b).filter((x) => x === "ready").length > readyCount);
    await b.getByText("实时在线", { exact: true }).waitFor();
    console.log("PASS 实时收发、已读及自动重连");
    // 断线后持久化消息仍可读，幂等重发不会生成第二条消息。
    await b.context().close();
    const payload = { clientKey: crypto.randomUUID(), kind: "TEXT", body: "离线期间的实验记录" };
    const first = await ok(a, path + "/messages", "POST", payload);
    const retry = await ok(a, path + "/messages", "POST", payload);
    assert.equal(first.id, retry.id);
    assert.equal(
      (await api(a, path + "/messages", "POST", { ...payload, body: "不同正文" })).status(),
      409,
    );
    b = await login("bob");
    await until(async () => (await ok(b, "/im/badge")).unread === 1);
    await b.goto(base + "/messages?peer=" + aid);
    await b.locator(".imBubble").getByText(payload.body, { exact: true }).waitFor();
    await until(async () => (await ok(b, "/im/badge")).unread === 0);
    await b.getByRole("button", { name: /置顶/ }).click();
    await b.getByRole("button", { name: /免打扰/ }).click();
    await until(async () => {
      const c = (await ok(b, "/im/overview")).conversations[0];
      return c.pinned && c.muted;
    });
    await b.getByLabel("搜索聊天记录").fill("离线期间");
    await b.getByLabel("搜索聊天记录").press("Enter");
    await b.getByRole("button", { name: /返回聊天/ }).waitFor();
    await until(async () => (await b.locator(".imBubble").count()) === 1);
    await b.getByRole("button", { name: /返回聊天/ }).click();
    console.log("PASS 离线恢复、搜索和个人设置");
    // 图片上传复用后端校验，只有这两个会话成员可读取实际 PNG。
    const png = Buffer.from(
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aU3sAAAAASUVORK5CYII=",
      "base64",
    );
    const image = await ok(a, path + "/images", "POST", undefined, {
      clientKey: crypto.randomUUID(),
      file: { name: "tiny.png", mimeType: "image/png", buffer: png },
    });
    assert.equal((await api(b, image.imageUrl.replace("/api", ""))).status(), 200);
    assert.equal((await api(admin, image.imageUrl.replace("/api", ""))).status(), 404);
    await b.locator(".imBubble img").waitFor({ timeout: 5000 });
    console.log("PASS 聊天图片与权限");
    // 分享公开笔记只保存原始编号，撤回后查历史卡片失效。
    const publicPost = await ok(a, "/posts", "POST", {
      title: "IM 公开笔记 " + suffix,
      body: "公开的实验说明",
      tags: [],
      visibility: "PUBLIC",
      publicConsent: true,
    });
    // 复现附件场景：经验社区成员资料弹窗之上的好友申请弹窗，检查桌面和手机布局。
    await admin.goto(base + "/community");
    const authorPost = admin.locator(".communityPostCard").filter({ hasText: publicPost.title });
    await authorPost
      .locator(".communityAuthor")
      .getByRole("button", { name: /IM alice/ })
      .click();
    const communityMember = admin.getByRole("dialog", { name: "社区成员" });
    await communityMember.getByRole("button", { name: /添加好友/ }).click();
    const communityRequest = admin.getByRole("dialog", { name: /添加好友 ·/ });
    await checkFriendRequestLayout(communityRequest, 0);
    await admin.setViewportSize({ width: 390, height: 844 });
    await communityRequest.getByLabel("好友验证消息").fill("验".repeat(200));
    await checkFriendRequestLayout(communityRequest, 200);
    await communityRequest.getByRole("button", { name: /取\s*消/ }).click();
    await communityMember.locator(".ant-modal-close").click();
    await admin.setViewportSize({ width: 1440, height: 1000 });
    console.log("PASS 经验社区好友申请弹窗桌面与390px布局，字数及操作按钮无重叠");
    const privatePost = await ok(a, "/posts", "POST", {
      title: "IM 私密草稿 " + suffix,
      body: "私密实验说明",
      tags: [],
      visibility: "PRIVATE",
      publicConsent: false,
    });
    const options = await ok(a, "/im/share-options?kind=POST&q=" + suffix);
    assert(options.some((p) => p.id === publicPost.id));
    assert(!options.some((p) => p.id === privatePost.id));
    assert.equal(
      (
        await api(a, path + "/messages", "POST", {
          clientKey: crypto.randomUUID(),
          kind: "POST",
          body: String(privatePost.id),
        })
      ).status(),
      404,
    );
    await a.getByRole("button", { name: /分享笔记/ }).click();
    await a.getByRole("button", { name: publicPost.title, exact: true }).click();
    await b.locator(".imShare").getByText(publicPost.title).waitFor({ timeout: 5000 });
    await b.locator(".imShare").getByText(publicPost.title).click();
    await b.waitForURL("**/community?tab=latest&post=" + publicPost.id);
    const deleted = await api(
      a,
      "/posts/" + publicPost.id + "?revision=" + publicPost.revision,
      "DELETE",
    );
    assert(deleted.ok(), await deleted.text());
    assert((await ok(a, path + "/messages")).find((m) => m.kind === "POST").share === null);
    // 实际上传公开/私人 Markdown 文档，验证分享卡片与下架权限。
    async function uploadDoc(page, endpoint, title) {
      const meta = { title, authors: "", description: "", tags: [], revision: 1 };
      return (
        await ok(page, endpoint, "POST", undefined, {
          metadata: {
            name: "metadata.json",
            mimeType: "application/json",
            buffer: Buffer.from(JSON.stringify(meta)),
          },
          file: {
            name: "experiment.md",
            mimeType: "text/markdown",
            buffer: Buffer.from("# " + title + "\n\n实验验收文档"),
          },
        })
      ).document;
    }
    const publicDoc = await uploadDoc(admin, "/admin/documents", "IM 公开文档 " + suffix);
    const privateDoc = await uploadDoc(a, "/documents", "IM 私人文档 " + suffix);
    const docOptions = await ok(a, "/im/share-options?kind=DOCUMENT&q=" + suffix);
    assert(docOptions.some((d) => d.id === publicDoc.id));
    assert(!docOptions.some((d) => d.id === privateDoc.id));
    assert.equal(
      (
        await api(a, path + "/messages", "POST", {
          clientKey: crypto.randomUUID(),
          kind: "DOCUMENT",
          body: String(privateDoc.id),
        })
      ).status(),
      404,
    );
    await b.goto(base + "/messages?peer=" + aid);
    await a.getByRole("button", { name: /分享公开文档/ }).click();
    await a.getByRole("dialog", { name: "分享公开文档" }).getByPlaceholder("搜索标题").fill(suffix);
    await a
      .getByRole("dialog", { name: "分享公开文档" })
      .getByPlaceholder("搜索标题")
      .press("Enter");
    await a.getByRole("button", { name: publicDoc.title, exact: true }).click();
    await b.locator(".imShare").getByText(publicDoc.title).waitFor({ timeout: 5000 });
    await b.locator(".imShare").getByText(publicDoc.title).click();
    await b.getByText("实验验收文档", { exact: true }).waitFor();
    await ok(admin, "/admin/documents/" + publicDoc.id + "/status", "PATCH", {
      published: false,
      revision: publicDoc.revision,
    });
    assert((await ok(a, path + "/messages")).find((m) => m.kind === "DOCUMENT").share === null);
    console.log("PASS 公开文档、私人文档权限及下架");
    // 群聊真实浏览器流程：创建、编辑、头像、普通成员邀请、群主移除和转让。
    const adminId = (await ok(admin, "/me")).id;
    await a.goto(base + "/messages");
    await b.goto(base + "/messages");
    await a.getByRole("button", { name: /创建群聊/ }).click();
    const create = a.getByRole("dialog", { name: "创建群聊" });
    await create.getByLabel("群名称").fill("科研协作群 " + suffix);
    await create.getByLabel("群备注").fill("每周同步实验进展");
    await create.getByRole("combobox", { name: "邀请好友", exact: true }).click();
    await a.getByRole("option", { name: "IM bob " + suffix }).click();
    await create.getByRole("combobox", { name: "邀请好友", exact: true }).press("Escape");
    const createResponse = a.waitForResponse(
      (r) => r.url().endsWith("/api/im/groups") && r.request().method() === "POST",
    );
    await create.getByRole("button", { name: "创建群聊", exact: true }).click();
    const groupResponse = await createResponse;
    assert(groupResponse.ok(), await groupResponse.text());
    await a.waitForURL(/messages\?group=\d+$/);
    const groupId = Number(new URL(a.url()).searchParams.get("group"));
    const groupPath = "/im/groups/" + groupId;
    const groupChat = "/im/conversations/" + groupId;
    console.log("PASS 群聊创建");
    let group = await ok(a, groupPath);
    assert.equal(group.ownerId, aid);
    assert.equal(group.members.length, 2);
    assert.equal((await api(admin, groupPath)).status(), 404);
    assert.equal((await api(admin, groupChat + "/messages")).status(), 404);
    await b
      .locator(".imConversation")
      .getByText("科研协作群 " + suffix, { exact: true })
      .click();
    await a.getByLabel("消息正文").fill("入群前的历史消息");
    await a.getByRole("button", { name: /发\s*送/ }).click();
    await b
      .locator(".imBubble")
      .getByText("入群前的历史消息", { exact: true })
      .waitFor({ timeout: 5000 });
    // 群消息发送者头像打开好友资料，既有好友可直接跳转原来的私聊。
    await b.getByRole("button", { name: "查看 IM alice " + suffix + " 的成员资料" }).click();
    await b
      .getByRole("dialog", { name: "群成员资料" })
      .getByRole("button", { name: /发送消息/ })
      .click();
    await b.waitForURL("**/messages?peer=" + aid);
    await b.goto(base + "/messages?group=" + groupId);
    await b.getByLabel("消息正文").waitFor();
    console.log("PASS 群消息头像进入好友私聊");
    console.log("PASS 双人群聊实时消息");
    // 群主编辑群资料和真实上传头像，普通成员没有这些管理按钮，伪造请求也会被拒绝。
    await a.getByRole("button", { name: /群聊设置/ }).click();
    const ownerDrawer = a.locator(".ant-drawer-open");
    await ownerDrawer.getByRole("button", { name: "编辑群资料" }).click();
    const edit = a.getByRole("dialog", { name: "编辑群资料" });
    await edit.getByLabel("编辑群名称").fill("视觉研究讨论群 " + suffix);
    await edit.getByLabel("编辑群备注").fill("共享复现实验与论文阅读");
    await edit.getByRole("button", { name: /保\s*存/ }).click();
    await until(async () => (await ok(a, groupPath)).name === "视觉研究讨论群 " + suffix);
    await ownerDrawer
      .getByLabel("群头像文件")
      .setInputFiles({ name: "group.png", mimeType: "image/png", buffer: png });
    await until(async () => !!(await ok(a, groupPath)).avatar);
    group = await ok(a, groupPath);
    assert.equal((await api(b, group.avatar.replace("/api", ""))).status(), 200);
    assert.equal((await api(admin, group.avatar.replace("/api", ""))).status(), 404);
    assert.equal(
      (
        await api(b, groupPath, "PUT", { name: "越权编辑", remark: "", revision: group.revision })
      ).status(),
      403,
    );
    assert.equal(
      (
        await api(b, groupPath + "/avatar", "POST", undefined, {
          revision: String(group.revision),
          file: { name: "group.png", mimeType: "image/png", buffer: png },
        })
      ).status(),
      403,
    );
    assert.equal((await api(b, groupPath + "/members/" + aid, "DELETE")).status(), 403);
    await b.getByRole("button", { name: /群聊设置/ }).click();
    const memberDrawer = b.locator(".ant-drawer-open");
    await memberDrawer.getByText("共享复现实验与论文阅读", { exact: true }).waitFor();
    assert.equal(await memberDrawer.getByRole("button", { name: "编辑群资料" }).count(), 0);
    assert.equal(await memberDrawer.getByRole("button", { name: "更换群头像" }).count(), 0);
    assert.equal(await memberDrawer.getByRole("button", { name: "移除" }).count(), 0);
    console.log("PASS 群资料头像与群主管理权限");
    // 普通成员只邀请自己的好友，外部用户先成为好友再入群。
    assert.equal(
      (await api(b, groupPath + "/members", "POST", { memberIds: [adminId] })).status(),
      409,
    );
    const friend = await ok(b, "/im/friends/" + adminId + "/request", "POST", {
      message: "群聊验收",
    });
    await ok(admin, "/im/friends/" + bid + "/respond", "POST", {
      accept: true,
      revision: friend.revision,
    });
    const previous = await ok(a, groupChat + "/images", "POST", undefined, {
      clientKey: crypto.randomUUID(),
      file: { name: "history.png", mimeType: "image/png", buffer: png },
    });
    await memberDrawer.getByRole("combobox", { name: "邀请好友入群" }).click();
    await b.getByRole("option", { name: "IM admin " + suffix }).click();
    await memberDrawer.getByRole("combobox", { name: "邀请好友入群" }).press("Escape");
    await memberDrawer.getByRole("button", { name: /邀请入群/ }).click();
    await until(async () => (await ok(a, groupPath)).memberCount === 3);
    assert.equal((await ok(admin, groupChat + "/messages")).length, 0);
    assert.equal((await api(admin, previous.imageUrl.replace("/api", ""))).status(), 404);
    await admin.goto(base + "/messages?group=" + groupId);
    await admin.getByLabel("消息正文").waitFor();
    await ownerDrawer.locator(".ant-drawer-close").click();
    await memberDrawer.locator(".ant-drawer-close").click();
    await a.getByLabel("消息正文").fill("三人群聊实时消息");
    await a.getByRole("button", { name: /发\s*送/ }).click();
    await b
      .locator(".imBubble")
      .getByText("三人群聊实时消息", { exact: true })
      .waitFor({ timeout: 5000 });
    await admin
      .locator(".imBubble")
      .getByText("三人群聊实时消息", { exact: true })
      .waitFor({ timeout: 5000 });
    assert.equal((await ok(admin, groupChat + "/messages")).length, 1);
    // 群成员列表中未加好友的头像复用已有好友申请流程。
    await a.getByRole("button", { name: /群聊设置/ }).click();
    await ownerDrawer
      .getByRole("button", { name: "查看 IM admin " + suffix + " 的成员资料" })
      .click();
    const profile = a.getByRole("dialog", { name: "群成员资料" });
    await profile.getByRole("button", { name: /添加好友/ }).click();
    const friendRequest = a.getByRole("dialog", { name: /添加好友 ·/ });
    await friendRequest.getByLabel("好友验证消息").fill("群友申请验收");
    await friendRequest.getByRole("button", { name: "发送申请" }).click();
    await until(async () => (await ok(a, "/im/friends/" + adminId)).state === "OUTGOING");
    await profile.locator(".ant-modal-close").click();
    await ownerDrawer.locator(".ant-drawer-close").click();
    console.log("PASS 群成员头像发起好友申请");
    // 先选择 Bob 一人，群中其他成员不响铃，也无法直接通过信令/加入接口进入该通话。
    assert.equal(
      (
        await api(a, "/im/calls/start", "POST", {
          conversationId: groupId,
          clientId: "invalid-member-selection",
          memberIds: [9999999999],
        })
      ).status(),
      409,
    );
    await a
      .locator(".imChatHead")
      .getByRole("button", { name: /群语音通话/ })
      .click();
    let picker = a.getByRole("dialog", { name: "选择群通话成员" });
    await picker.getByRole("checkbox", { name: "IM bob " + suffix }).check();
    await picker.getByRole("button", { name: /发起通话/ }).click();
    const selectiveIncoming = b.getByRole("dialog", { name: "群语音通话邀请" });
    await selectiveIncoming.waitFor();
    const selectiveCall = await activeCall(a, groupId);
    assert(selectiveCall);
    assert.deepEqual(
      selectiveCall.invitees.map((person) => person.id),
      [bid],
    );
    assert.equal(await activeCall(admin, groupId), undefined);
    assert.equal(await admin.getByRole("dialog", { name: "群语音通话邀请" }).count(), 0);
    assert.equal(
      (
        await api(admin, "/im/calls/" + selectiveCall.id + "/join", "POST", {
          clientId: "uninvited-device",
        })
      ).status(),
      404,
    );
    await selectiveIncoming.getByRole("button", { name: "加入通话" }).click();
    await until(async () => (await mediaConnected(a, 1)) && (await mediaConnected(b, 1)), 25000);
    const floatingCall = a.getByRole("dialog", { name: "群语音通话" });
    const header = floatingCall.locator(".imCallWindowHeader");
    const beforeDrag = await floatingCall.boundingBox();
    const handle = await header.boundingBox();
    await a.mouse.move(handle.x + handle.width / 2, handle.y + handle.height / 2);
    await a.mouse.down();
    await a.mouse.move(handle.x + handle.width / 2 - 150, handle.y + handle.height / 2 - 100, {
      steps: 8,
    });
    await a.mouse.up();
    const afterDrag = await floatingCall.boundingBox();
    assert(afterDrag.x < beforeDrag.x - 100 && afterDrag.y < beforeDrag.y - 50);
    await a.getByLabel("消息正文").fill("通话时继续输入群消息");
    // 普通群成员在已连接的通话中追加邀请未受邀的第三人，原有双向语音不能中断。
    assert.equal(
      (
        await api(admin, "/im/calls/" + selectiveCall.id + "/invite", "POST", {
          clientId: "uninvited-device",
          memberIds: [aid],
        })
      ).status(),
      404,
    );
    await b
      .getByRole("dialog", { name: "群语音通话" })
      .getByRole("button", { name: /邀请成员/ })
      .click();
    const ongoingInvite = b.getByRole("dialog", { name: "邀请群成员加入通话" });
    await ongoingInvite.getByRole("checkbox", { name: "IM admin " + suffix }).check();
    await ongoingInvite.getByRole("button", { name: /邀请加入/ }).click();
    const adminIncoming = admin.getByRole("dialog", { name: "群语音通话邀请" });
    await adminIncoming.getByText("IM bob " + suffix, { exact: true }).waitFor();
    assert((await mediaConnected(a, 1)) && (await mediaConnected(b, 1)));
    const lateInvite = await activeCall(admin, groupId);
    assert.equal(lateInvite.id, selectiveCall.id);
    assert(
      new Date(lateInvite.myRingUntil).getTime() > new Date(selectiveCall.ringUntil).getTime(),
    );
    await adminIncoming.getByRole("button", { name: "加入通话" }).click();
    await until(
      async () =>
        (await mediaConnected(a, 2)) &&
        (await mediaConnected(b, 2)) &&
        (await mediaConnected(admin, 2)),
      25000,
    );
    await floatingCall.getByRole("button", { name: /挂\s*断/ }).click();
    await b
      .getByRole("dialog", { name: "群语音通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await admin
      .getByRole("dialog", { name: "群语音通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => !(await activeCall(a, groupId)));
    await until(async () => {
      const rows = (await ok(a, groupChat + "/messages")).filter(
        (m) => m.kind === "CALL" && m.call.id === selectiveCall.id,
      );
      return rows.length === 1 && rows[0].call.connected && rows[0].call.participantCount === 3;
    });
    await a
      .locator(".imCallRecord")
      .getByText(/群语音通话 · 通话时长/)
      .waitFor();
    console.log("PASS 群通话中邀请新成员、独立响铃期限、三人 RTP 与群通话历史");
    // 群未接记录也须按实际受邀人状态展示。
    await a
      .locator(".imChatHead")
      .getByRole("button", { name: /群语音通话/ })
      .click();
    picker = a.getByRole("dialog", { name: "选择群通话成员" });
    await picker.getByRole("checkbox", { name: "IM admin " + suffix }).check();
    await picker.getByRole("button", { name: /发起通话/ }).click();
    await admin.getByRole("dialog", { name: "群语音通话邀请" }).waitFor();
    const missedGroup = await activeCall(a, groupId);
    await a
      .getByRole("dialog", { name: "群语音通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => {
      const record = (await ok(admin, groupChat + "/messages")).find(
        (m) => m.kind === "CALL" && m.call.id === missedGroup.id,
      );
      return record?.call.missed && record.call.group && !record.call.connected;
    });
    await admin.locator(".imCallRecord").filter({ hasText: "未接群语音来电" }).waitFor();
    console.log("PASS 群聊未接来电");

    console.log("PASS 指定群通话参与者、未受邀权限、拖动窗口以及通话时使用聊天页面");

    // 群视频采用 WebRTC Mesh，三台浏览器各收到两条音频及视频流。
    console.log("开始群 WebRTC 视频及屏幕共享验收");
    await a
      .locator(".imChatHead")
      .getByRole("button", { name: /群视频通话/ })
      .click();
    picker = a.getByRole("dialog", { name: "选择群视频通话成员" });
    await picker.getByRole("checkbox", { name: "全选" }).check();
    await picker.getByRole("button", { name: /发起通话/ }).click();
    for (const page of [b, admin]) {
      await page
        .getByRole("dialog", { name: "群视频通话邀请" })
        .getByRole("button", { name: "视频接听" })
        .click();
    }
    await until(
      async () =>
        (await mediaConnected(a, 2)) &&
        (await mediaConnected(b, 2)) &&
        (await mediaConnected(admin, 2)),
      30000,
    );
    await until(
      async () =>
        (await videoReceived(a, "camera", 2)) &&
        (await videoReceived(b, "camera", 2)) &&
        (await videoReceived(admin, "camera", 2)),
      25000,
    );
    const groupVideo = a.getByRole("dialog", { name: "群视频通话" });
    await groupVideo.getByRole("button", { name: "共享屏幕" }).click();
    await until(
      async () =>
        (await videoReceived(b, "screen", 1)) && (await videoReceived(admin, "screen", 1)),
      20000,
    );
    await groupVideo.getByRole("button", { name: "停止共享" }).click();
    await until(
      async () =>
        (await videoReceived(b, "screen", 0)) && (await videoReceived(admin, "screen", 0)),
    );
    console.log("PASS 三人双向摄像头、共享屏幕同时送达两位群成员");
    await b
      .getByRole("dialog", { name: "群视频通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => (await mediaConnected(a, 1)) && (await mediaConnected(admin, 1)));
    await b.getByRole("button", { name: "加入群通话" }).click();
    await until(
      async () =>
        (await mediaConnected(a, 2)) &&
        (await mediaConnected(b, 2)) &&
        (await mediaConnected(admin, 2)),
      25000,
    );
    await b
      .getByRole("dialog", { name: "群视频通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => (await mediaConnected(a, 1)) && (await mediaConnected(admin, 1)));
    console.log("PASS 群视频退出后重新加入");
    await a
      .getByRole("dialog", { name: "群视频通话" })
      .getByRole("button", { name: "最小化" })
      .click();
    console.log("PASS 三人群视频真实双向 RTP，普通成员挂断后其余成员仍可通话");
    // 群主从页面移除成员。被移除者即使知道旧会话、头像、图片地址也立刻失去权限。
    await a.getByRole("button", { name: /群聊设置/ }).click();
    await ownerDrawer
      .locator(".imGroupMember")
      .filter({ hasText: "IM admin " + suffix })
      .getByRole("button", { name: "移除" })
      .click();
    await a
      .locator(".ant-modal-confirm")
      .filter({ hasText: "移除群成员" })
      .getByRole("button", { name: /移\s*除/ })
      .click();
    await until(async () => (await ok(a, groupPath)).memberCount === 2);
    assert.equal((await api(admin, groupChat + "/messages")).status(), 404);
    assert.equal(
      (
        await api(admin, groupChat + "/messages", "POST", {
          clientKey: crypto.randomUUID(),
          kind: "TEXT",
          body: "被移除后发消息",
        })
      ).status(),
      404,
    );
    assert.equal((await api(admin, group.avatar.replace("/api", ""))).status(), 404);
    await until(
      async () => !(await ok(admin, "/im/overview")).conversations.some((c) => c.id === groupId),
    );
    await until(
      async () =>
        await admin.evaluate(() =>
          window.voiceTestPeers.every((pc) => pc.connectionState === "closed"),
        ),
    );
    await a.locator(".imVoiceFloating").click();
    await a
      .getByRole("dialog", { name: "群视频通话" })
      .getByRole("button", { name: /挂\s*断/ })
      .click();
    await until(async () => !(await activeCall(a, groupId)));
    console.log("PASS 被移除群成员的媒体连接关闭");
    group = await ok(a, groupPath);
    await ok(a, groupPath + "/owner", "PUT", { memberId: bid, revision: group.revision });
    assert.equal((await ok(b, groupPath)).ownerId, bid);
    assert.equal(
      (
        await api(a, groupPath, "PUT", { name: "旧群主", remark: "", revision: group.revision + 1 })
      ).status(),
      403,
    );
    await ok(a, groupPath + "/leave", "POST");
    assert.equal((await api(a, groupChat + "/messages")).status(), 404);
    assert.equal((await ok(b, groupPath)).memberCount, 1);
    console.log(
      "PASS 群聊创建、群主改资料头像、普通成员邀请、三人实时消息、入群历史边界、踢人、转让及退出",
    );
    // 删除好友后仍可读历史，禁止继续发送。
    const relation = await ok(a, "/im/friends/" + bid);
    await ok(a, "/im/friends/" + bid + "?revision=" + relation.revision, "DELETE");
    assert.equal(
      (
        await api(a, path + "/messages", "POST", {
          clientKey: crypto.randomUUID(),
          kind: "TEXT",
          body: "禁止发送",
        })
      ).status(),
      409,
    );
    assert((await ok(b, path + "/messages")).length >= 4);
    console.log("PASS 好友申请、实时推送、已读、离线恢复、幂等、搜索、个人设置、图片、分享和权限");
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
