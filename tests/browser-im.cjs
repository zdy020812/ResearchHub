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
    // 等待前端接收新群资料修订号后再上传头像，避免测试直接给文件框赋值绕开保存中的按钮。
    await edit.waitFor({ state: "hidden" });
    await ownerDrawer.getByRole("heading", { name: "视觉研究讨论群 " + suffix }).waitFor();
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

    // 群聊 @ 选择指定成员，免打扰仍提醒，其他群成员只收到普通消息。
    await ok(b, groupChat + "/preferences", "PUT", { muted: true });
    await b.goto(base + "/dashboard");
    const mentionEditor = a.getByLabel("消息正文");
    const bobName = "IM bob " + suffix;
    await mentionEditor.fill("请 @");
    const mentionPicker = a.getByRole("listbox", { name: "选择群成员" });
    await mentionPicker.getByRole("option", { name: new RegExp(bobName) }).click();
    assert.equal(await mentionEditor.inputValue(), "请 @" + bobName + " ");
    await until(async () =>
      mentionEditor.evaluate((element) => element.selectionStart === element.value.length),
    );
    await a.keyboard.insertText("确认实验结果");
    const expectedMentionText = "请 @" + bobName + " 确认实验结果";
    assert.equal(await mentionEditor.inputValue(), expectedMentionText);
    await mentionEditor.press("Enter");
    const mentionToast = b
      .locator(".imMentionNotification")
      .getByText("IM alice " + suffix + " @了你", { exact: true });
    await mentionToast.waitFor();
    await b.locator(".imNavMention:visible").first().waitFor();
    const mentionMessage = (await ok(admin, groupChat + "/messages")).find(
      (m) => m.text === expectedMentionText,
    );
    assert(mentionMessage, "未找到完整的提及文字");
    assert.deepEqual(mentionMessage.mentions, [{ userId: bid, start: 2, end: 3 + bobName.length }]);
    const mentionBadge = await ok(b, "/im/badge");
    assert.equal(mentionBadge.mentions, 1);
    assert(mentionBadge.unread >= 1);
    assert.equal((await ok(admin, "/im/badge")).mentions, 0);
    assert.equal(await admin.locator(".imMentionNotification").count(), 0);
    await mentionToast.click();
    await b.waitForURL("**/messages?group=" + groupId);
    await b
      .locator(".imMentionMe")
      .getByText("@" + bobName, { exact: true })
      .waitFor();
    await until(async () => (await ok(b, "/im/badge")).mentions === 0);

    // 连续提及多位成员，使用键盘选择，取消修改过的提及可避免错误提醒。
    await b.goto(base + "/dashboard");
    await admin.goto(base + "/dashboard");
    await mentionEditor.fill("@bob");
    await mentionPicker.getByRole("option", { name: new RegExp(bobName) }).waitFor();
    await mentionEditor.press("Enter");
    await mentionEditor.pressSequentially("@admin");
    const adminName = "IM admin " + suffix;
    await mentionPicker.getByRole("option", { name: new RegExp(adminName) }).waitFor();
    await mentionEditor.press("Enter");
    await a.keyboard.insertText("一起确认");
    const multiText = await mentionEditor.inputValue();
    await mentionEditor.press("Enter");
    await until(
      async () =>
        (await ok(b, "/im/badge")).mentions === 1 && (await ok(admin, "/im/badge")).mentions === 1,
    );
    const multiMention = (await ok(a, groupChat + "/messages")).find((m) => m.text === multiText);
    assert.deepEqual(
      multiMention.mentions.map((item) => item.userId),
      [bid, adminId],
    );
    await ok(a, groupChat + "/messages/" + multiMention.id + "/recall", "POST");
    await until(
      async () =>
        (await ok(b, "/im/badge")).mentions === 0 && (await ok(admin, "/im/badge")).mentions === 0,
    );
    const recoveredMention = await ok(a, groupChat + "/messages/" + multiMention.id + "/reedit");
    assert.deepEqual(recoveredMention.mentions, multiMention.mentions);
    const ownMultiRecall = a.locator(".imRecallRow").getByRole("button", { name: "重新编辑" });
    await ownMultiRecall.click();
    await until(async () => (await mentionEditor.inputValue()) === multiText);
    await mentionEditor.fill("取消提及的普通消息");
    await mentionEditor.press("Enter");
    await until(async () =>
      (await ok(b, groupChat + "/messages")).some((m) => m.text === "取消提及的普通消息"),
    );
    assert.equal((await ok(b, "/im/badge")).mentions, 0);
    assert.equal((await ok(admin, "/im/badge")).mentions, 0);

    // 非成员、私聊和伪造昵称均不能建立提及，重复请求只产生一条提醒。
    const invalidMention = {
      clientKey: crypto.randomUUID(),
      kind: "TEXT",
      body: "@" + bobName,
      mentions: [{ userId: 9999999999, start: 0, end: bobName.length + 1 }],
    };
    assert.equal((await api(a, groupChat + "/messages", "POST", invalidMention)).status(), 409);
    const validMention = {
      ...invalidMention,
      clientKey: crypto.randomUUID(),
      mentions: [{ userId: bid, start: 0, end: bobName.length + 1 }],
    };
    assert.equal((await api(a, path + "/messages", "POST", validMention)).status(), 400);
    assert.equal(
      (
        await api(a, groupChat + "/messages", "POST", {
          ...validMention,
          mentions: [{ ...validMention.mentions[0], userId: adminId }],
        })
      ).status(),
      409,
    );
    const firstMention = await ok(a, groupChat + "/messages", "POST", validMention);
    const duplicateMention = await ok(a, groupChat + "/messages", "POST", validMention);
    assert.equal(firstMention.id, duplicateMention.id);
    assert.equal((await ok(b, "/im/badge")).mentions, 1);
    await ok(b, groupChat + "/delete-messages", "POST", { messageIds: [firstMention.id] });
    assert.equal((await ok(b, "/im/badge")).mentions, 0);
    await ok(b, groupChat + "/preferences", "PUT", { muted: false });
    await b.goto(base + "/messages?group=" + groupId);
    await admin.goto(base + "/messages?group=" + groupId);
    // 等待最后一条发送确认与自动滚动完成，再继续操作前面的历史消息。
    await a
      .locator(".imMessageRow")
      .filter({
        has: a.getByRole("button", { name: "消息操作 " + firstMention.seq, exact: true }),
      })
      .locator(".imBubble")
      .getByText(firstMention.text, { exact: true })
      .waitFor();
    console.log(
      "PASS 群成员选择、指定与多人提及、全局实时提醒、免打扰、已读与撤回、重新编辑及成员权限",
    );

    // 右键消息操作：复制、指定引用、逐条多选转发与个人删除。
    await a.context().grantPermissions(["clipboard-read", "clipboard-write"]);
    const groupText = a.locator(".imMessageRow").filter({ hasText: "三人群聊实时消息" });
    await groupText.getByRole("button", { name: /消息操作/ }).click();
    await a.getByRole("menuitem", { name: /复制/ }).click();
    await until(
      async () => (await a.evaluate(() => navigator.clipboard.readText())) === "三人群聊实时消息",
    );
    await a.getByRole("menuitem", { name: /复制/ }).waitFor({ state: "hidden" });
    const preJoin = (await ok(a, groupChat + "/messages")).find(
      (m) => m.text === "入群前的历史消息",
    );
    await a
      .locator(".imMessageRow")
      .filter({ hasText: "入群前的历史消息" })
      .getByRole("button", { name: /消息操作/ })
      .click();
    await a.getByRole("menuitem", { name: /引用/ }).click();
    await a.getByRole("menuitem", { name: /引用/ }).waitFor({ state: "hidden" });
    assert(await a.locator(".imQuoteDraft").isVisible());
    await a.getByLabel("消息正文").fill("回复之前的讨论");
    await a.getByRole("button", { name: /发\s*送/ }).click();
    await until(async () =>
      (await ok(b, groupChat + "/messages")).some(
        (m) =>
          m.text === "回复之前的讨论" &&
          m.quote?.id === preJoin.id &&
          m.quote.text === "入群前的历史消息",
      ),
    );
    const restrictedQuote = (await ok(admin, groupChat + "/messages")).find(
      (m) => m.text === "回复之前的讨论",
    );
    assert.equal(restrictedQuote.quote.unavailable, true);
    assert.equal(restrictedQuote.quote.text, undefined);
    assert.equal(
      (
        await api(admin, groupChat + "/messages", "POST", {
          clientKey: crypto.randomUUID(),
          kind: "TEXT",
          body: "越权引用",
          quoteId: preJoin.id,
        })
      ).status(),
      404,
    );
    console.log("PASS 复制文字、群聊引用及入群前历史权限");

    // 私聊转发到群聊：按原序号生成新的文字与图片消息，原图片链接仍不向群成员开放。
    await a.goto(base + "/messages?peer=" + bid);
    const originalText = (await ok(a, path + "/messages")).find(
      (m) => m.text === "实验数据已经准备好了",
    );
    const textRow = a.locator(".imMessageRow").filter({ hasText: "实验数据已经准备好了" });
    await a.setViewportSize({ width: 390, height: 844 });
    await textRow.getByRole("button", { name: /消息操作/ }).click();
    await a.getByRole("menuitem", { name: /多选/ }).click();
    await a.getByRole("menuitem", { name: /多选/ }).waitFor({ state: "hidden" });
    assert(await a.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await a.setViewportSize({ width: 1440, height: 1000 });
    const imageRow = a.locator(".imMessageRow").filter({ has: a.locator(".imBubble img") });
    await imageRow.getByRole("checkbox").check();
    await a.locator(".imSelectionBar").getByRole("button", { name: "逐条转发" }).click();
    const forward = a.getByRole("dialog", { name: "转发消息" });
    await forward.getByRole("radio", { name: new RegExp("视觉研究讨论群 " + suffix) }).check();
    await forward.getByRole("button", { name: /转发/ }).click();
    await until(
      async () =>
        (await ok(admin, groupChat + "/messages")).filter((m) => m.forwarded).length === 2,
    );
    const forwarded = (await ok(admin, groupChat + "/messages")).filter((m) => m.forwarded);
    assert.equal(forwarded[0].text, originalText.text);
    assert.equal(forwarded[1].kind, "IMAGE");
    assert.notEqual(forwarded[1].id, image.id);
    assert.equal((await api(admin, forwarded[1].imageUrl.replace("/api", ""))).status(), 200);
    assert.equal((await api(admin, image.imageUrl.replace("/api", ""))).status(), 404);
    assert.equal(
      (
        await api(admin, path + "/forward", "POST", {
          targetConversationId: groupId,
          messageIds: [image.id],
          clientKey: crypto.randomUUID(),
        })
      ).status(),
      404,
    );
    console.log("PASS 多选逐条转发、图片接收权限、原消息独立");

    // 合并转发保存一条独立卡片，收方按原发送顺序查看完整记录及图片。
    await forward.waitFor({ state: "hidden" });
    await textRow.locator(".imBubble").click({ button: "right" });
    await a.getByRole("menuitem", { name: /多选/ }).click();
    await a.getByRole("menuitem", { name: /多选/ }).waitFor({ state: "hidden" });
    await imageRow.getByRole("checkbox").check();
    await a.locator(".imSelectionBar").getByRole("button", { name: "合并转发" }).click();
    const mergeDialog = a.getByRole("dialog", { name: "合并转发" });
    await mergeDialog.getByRole("radio", { name: new RegExp("视觉研究讨论群 " + suffix) }).check();
    await mergeDialog.getByRole("button", { name: "合并转发" }).click();
    await mergeDialog.waitFor({ state: "hidden" });
    await until(
      async () =>
        (await ok(admin, groupChat + "/messages")).filter((m) => m.kind === "MERGED").length === 1,
    );
    const merged = (await ok(admin, groupChat + "/messages")).find((m) => m.kind === "MERGED");
    assert.equal(merged.merged.count, 2);
    assert.equal(merged.merged.preview[0].text, originalText.text);
    // 合并卡片创建后修改成员头像，接收者打开记录必须使用当前头像。
    const updatedAvatar = await ok(a, "/me/avatar", "POST", undefined, {
      file: { name: "avatar.png", mimeType: "image/png", buffer: png },
    });
    assert(updatedAvatar.avatar);
    await admin.setViewportSize({ width: 390, height: 844 });
    await admin.getByRole("button", { name: "查看聊天记录" }).click();
    const recordDialog = admin.getByRole("dialog", { name: "聊天记录" });
    await recordDialog.locator(".imMergedDetailRow").first().waitFor();
    assert.equal(await recordDialog.locator(".imMergedDetailRow").count(), 2);
    await recordDialog.getByText(originalText.text, { exact: true }).waitFor();
    await recordDialog.locator(".imMergedImage").waitFor();
    assert(await admin.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    const recordPath = "/im/merged-messages/" + merged.id;
    const details = await ok(admin, recordPath);
    assert.deepEqual(
      details.map((item) => item.kind),
      ["TEXT", "IMAGE"],
    );
    assert.equal(details[0].senderName, "IM alice " + suffix);
    assert.equal(details[0].senderAvatar, updatedAvatar.avatar);
    await recordDialog.locator(".imMergedDetailRow").first().locator(".ant-avatar img").waitFor();
    assert.equal(
      await recordDialog
        .locator(".imMergedDetailRow")
        .first()
        .locator(".ant-avatar img")
        .getAttribute("src"),
      updatedAvatar.avatar,
    );
    assert(details.every((item) => item.sentAt));
    assert.equal((await api(admin, details[1].imageUrl.replace("/api", ""))).status(), 200);
    assert.equal((await api(admin, image.imageUrl.replace("/api", ""))).status(), 404);
    await recordDialog.locator(".ant-modal-close").click();
    await admin.setViewportSize({ width: 1440, height: 1000 });

    // 再次转发聊天记录仍为一张卡片，目标会话以外的成员无法直接读详情和图片。
    const adminDirect = (await ok(admin, "/im/friends/" + bid)).conversationId;
    const resend = {
      targetConversationId: adminDirect,
      messageIds: [merged.id],
      clientKey: crypto.randomUUID(),
    };
    const [copiedRecord] = await ok(admin, groupChat + "/forward", "POST", resend);
    const [sameRecord] = await ok(admin, groupChat + "/forward", "POST", resend);
    assert.equal(copiedRecord.id, sameRecord.id);
    assert.equal(copiedRecord.kind, "MERGED");
    const copiedPath = "/im/merged-messages/" + copiedRecord.id;
    assert.equal((await api(a, copiedPath)).status(), 404);
    const copiedDetail = await ok(b, copiedPath);
    assert.equal((await api(a, copiedDetail[1].imageUrl.replace("/api", ""))).status(), 404);
    assert.equal((await api(b, copiedDetail[1].imageUrl.replace("/api", ""))).status(), 200);

    // 再次合并已有卡片时展开内部记录并保持顺序，重试仍生成同一条消息。
    const newText = await ok(admin, "/im/conversations/" + adminDirect + "/messages", "POST", {
      clientKey: crypto.randomUUID(),
      kind: "TEXT",
      body: "合并记录补充",
    });
    const flatten = {
      targetConversationId: groupId,
      messageIds: [newText.id, copiedRecord.id],
      clientKey: crypto.randomUUID(),
      merge: true,
    };
    const [flattened] = await ok(
      admin,
      "/im/conversations/" + adminDirect + "/forward",
      "POST",
      flatten,
    );
    const [retried] = await ok(
      admin,
      "/im/conversations/" + adminDirect + "/forward",
      "POST",
      flatten,
    );
    assert.equal(flattened.id, retried.id);
    const flattenedItems = await ok(a, "/im/merged-messages/" + flattened.id);
    assert.deepEqual(
      flattenedItems.map((item) => item.kind),
      ["TEXT", "IMAGE", "TEXT"],
    );
    assert.equal(flattenedItems[2].text, "合并记录补充");
    assert.equal(flattenedItems[0].senderAvatar, updatedAvatar.avatar);
    await ok(a, groupChat + "/delete-messages", "POST", { messageIds: [merged.id] });
    assert.equal((await api(a, recordPath)).status(), 404);
    assert.equal((await api(a, details[1].imageUrl.replace("/api", ""))).status(), 404);
    assert.equal((await api(admin, recordPath)).status(), 200);
    console.log("PASS 合并转发卡片、移动端详情、再次转发、幂等、展开合并及目标会话附件授权");

    // 群聊的撤回提示实时出现在所有成员的聊天中，引用与搜索同时失效。
    const recallText = await ok(a, groupChat + "/messages", "POST", {
      clientKey: crypto.randomUUID(),
      kind: "TEXT",
      body: "需要撤回的群聊消息",
    });
    const recallPath = groupChat + "/messages/" + recallText.id + "/recall";
    const reeditPath = groupChat + "/messages/" + recallText.id + "/reedit";
    assert.equal((await api(a, reeditPath)).status(), 404);
    const quotedRecall = await ok(b, groupChat + "/messages", "POST", {
      clientKey: crypto.randomUUID(),
      kind: "TEXT",
      body: "引用待撤回的消息",
      quoteId: recallText.id,
    });
    assert.equal((await api(b, recallPath, "POST")).status(), 404);
    await a.goto(base + "/messages?group=" + groupId);
    await b.goto(base + "/messages?group=" + groupId);
    const recallRow = a
      .locator(".imMessageRow")
      .filter({ has: a.getByText(recallText.text, { exact: true }) });
    await recallRow.locator(".imBubble").click({ button: "right" });
    await a.getByRole("menuitem", { name: "撤回" }).click();
    await a
      .locator(".imRecallRow")
      .filter({
        has: a.getByRole("button", { name: "消息操作 " + recallText.seq, exact: true }),
      })
      .locator(".imRecallNotice")
      .getByText("你撤回了一条消息", { exact: true })
      .waitFor();
    for (const page of [b, admin]) {
      await page
        .locator(".imRecallRow")
        .filter({
          has: page.getByRole("button", { name: "消息操作 " + recallText.seq, exact: true }),
        })
        .locator(".imRecallNotice")
        .getByText("IM alice " + suffix + " 撤回了一条消息", { exact: true })
        .waitFor();
      const rows = await ok(page, groupChat + "/messages");
      const withdrawn = rows.find((m) => m.id === recallText.id);
      assert.equal(withdrawn.recalled, true);
      assert.equal(withdrawn.text, undefined);
      assert.equal(rows.find((m) => m.id === quotedRecall.id).quote.unavailable, true);
      assert.deepEqual(
        await ok(page, groupChat + "/messages?search=" + encodeURIComponent(recallText.text)),
        [],
      );
    }
    assert.equal((await ok(a, recallPath, "POST")).recalled, true);
    assert.equal(
      (
        await api(b, groupChat + "/forward", "POST", {
          targetConversationId: adminDirect,
          messageIds: [recallText.id],
          clientKey: crypto.randomUUID(),
        })
      ).status(),
      409,
    );
    await b.locator(".imMessageQuote").getByText("原消息已不可用").first().waitFor();

    // 仅发送者可以重新读取已撤回文字，普通消息接口仍然只返回撤回提示。
    const ownRecovered = await api(a, reeditPath);
    assert.equal(ownRecovered.status(), 200);
    assert(ownRecovered.headers()["cache-control"].includes("no-store"));
    assert.deepEqual(await ownRecovered.json(), { text: recallText.text });
    for (const page of [b, admin]) {
      assert.equal((await api(page, reeditPath)).status(), 404);
      assert.equal(await page.getByRole("button", { name: "重新编辑" }).count(), 0);
    }
    assert.equal((await api(a, path + "/messages/" + recallText.id + "/reedit")).status(), 404);
    const groupEdit = a
      .locator(".imRecallRow")
      .filter({
        has: a.getByRole("button", { name: "消息操作 " + recallText.seq, exact: true }),
      })
      .getByRole("button", { name: "重新编辑" });
    const editor = a.getByLabel("消息正文");
    await groupEdit.click();
    await until(async () => (await editor.inputValue()) === recallText.text);
    await until(async () => editor.evaluate((element) => document.activeElement === element));
    // 已有其他未发送内容时先确认；取消仍保留用户原先输入的文字。
    await editor.fill("暂未发送的其他草稿");
    await groupEdit.click();
    const replaceDraft = a.getByRole("dialog").filter({ hasText: "替换当前草稿？" });
    await replaceDraft.getByRole("button", { name: /取\s*消/ }).click();
    await replaceDraft.waitFor({ state: "hidden" });
    assert.equal(await editor.inputValue(), "暂未发送的其他草稿");
    await groupEdit.click();
    await replaceDraft.getByRole("button", { name: /替\s*换/ }).click();
    await replaceDraft.waitFor({ state: "hidden" });
    await until(async () => (await editor.inputValue()) === recallText.text);
    await until(async () => editor.evaluate((element) => document.activeElement === element));
    await editor.fill("修改后重新发送的群聊文字");
    await editor.press("Enter");
    await b.locator(".imBubble").getByText("修改后重新发送的群聊文字", { exact: true }).waitFor();
    const groupAfterEdit = await ok(b, groupChat + "/messages");
    assert(groupAfterEdit.find((m) => m.id === recallText.id).recalled);
    assert.notEqual(
      groupAfterEdit.find((m) => m.text === "修改后重新发送的群聊文字").id,
      recallText.id,
    );
    // 刷新页面仍可重新编辑此前撤回的本人文字。
    await a.reload();
    await groupEdit.click();
    await until(async () => (await editor.inputValue()) === recallText.text);
    await editor.fill("");

    // 私聊图片撤回后，接收者无法通过原始附件地址再次读取。
    const recallImage = await ok(a, path + "/images", "POST", undefined, {
      clientKey: crypto.randomUUID(),
      file: { name: "recall.png", mimeType: "image/png", buffer: png },
    });
    await ok(a, path + "/messages/" + recallImage.id + "/recall", "POST");
    assert.equal((await api(b, recallImage.imageUrl.replace("/api", ""))).status(), 404);
    assert.equal(
      (await ok(b, path + "/messages")).find((m) => m.id === recallImage.id).recalled,
      true,
    );
    assert.equal((await api(a, path + "/messages/" + recallImage.id + "/reedit")).status(), 404);
    // 私聊也使用相同的文字恢复入口，接收者始终无权读取撤回的文字。
    const privateRecall = await ok(a, path + "/messages", "POST", {
      clientKey: crypto.randomUUID(),
      kind: "TEXT",
      body: "私聊文字撤回测试",
    });
    const privateReeditPath = path + "/messages/" + privateRecall.id + "/reedit";
    await ok(a, path + "/messages/" + privateRecall.id + "/recall", "POST");
    assert.equal((await api(b, privateReeditPath)).status(), 404);
    // 聊天记录卡片本身也能整体撤回，详情与其图片接口同步失效。
    await ok(
      admin,
      "/im/conversations/" + adminDirect + "/messages/" + copiedRecord.id + "/recall",
      "POST",
    );
    assert.equal((await api(b, copiedPath)).status(), 404);
    assert.equal((await api(b, copiedDetail[1].imageUrl.replace("/api", ""))).status(), 404);
    // 通过隔离测试命名空间调整一条消息的发送时间，验证服务端严格执行120秒限制。
    const aged = await ok(a, path + "/messages", "POST", {
      clientKey: crypto.randomUUID(),
      kind: "TEXT",
      body: "发送超过两分钟的消息",
    });
    assert(/^[a-f0-9]+$/.test(suffix) && Number.isSafeInteger(aged.id));
    require("node:child_process").execFileSync(
      process.env.MYSQL_CLI || "/usr/local/mysql/bin/mysql",
      [
        "-h",
        process.env.MYSQL_HOST,
        "-P",
        process.env.MYSQL_PORT,
        "-u",
        process.env.MYSQL_USERNAME,
        "-N",
        "researchhub",
        "-e",
        "UPDATE im_message msg JOIN im_conversation c ON c.id=msg.conversation_id " +
          "SET msg.created_at=UTC_TIMESTAMP(6)-INTERVAL 121 SECOND WHERE c.namespace='researchhub:test:im:" +
          suffix +
          ":' AND msg.id=" +
          aged.id,
      ],
      { env: { ...process.env, MYSQL_PWD: process.env.MYSQL_PASSWORD }, stdio: "pipe" },
    );
    assert.equal((await api(a, path + "/messages/" + aged.id + "/recall", "POST")).status(), 409);
    await a.goto(base + "/messages?peer=" + bid);
    const privateEdit = a.getByRole("button", { name: "重新编辑" });
    await privateEdit.click();
    assert.equal(await privateEdit.count(), 1);
    await until(async () => (await editor.inputValue()) === privateRecall.text);
    await editor.fill("私聊修改后重新发送");
    await editor.press("Enter");
    await until(async () =>
      (await ok(b, path + "/messages")).some((m) => m.text === "私聊修改后重新发送"),
    );
    assert((await ok(b, path + "/messages")).find((m) => m.id === privateRecall.id).recalled);
    await ok(a, path + "/delete-messages", "POST", { messageIds: [privateRecall.id] });
    assert.equal((await api(a, privateReeditPath)).status(), 404);
    console.log("PASS 私聊与群聊重新编辑、撤回提示保留、草稿确认、刷新后恢复及原文字隐私权限");
    const expiredRow = a.locator(".imMessageRow").filter({ hasText: aged.text });
    await expiredRow.getByRole("button", { name: /消息操作/ }).click();
    await a.getByRole("menuitem", { name: /复制/ }).waitFor();
    assert.equal(await a.getByRole("menuitem", { name: "撤回" }).count(), 0);
    await a.keyboard.press("Escape");
    await a.getByRole("menuitem", { name: /复制/ }).waitFor({ state: "hidden" });
    console.log(
      "PASS 当前头像、群聊实时撤回、私聊图片撤回、合并卡片撤回、引用与搜索失效及两分钟限制",
    );

    const secondDevice = await login("alice");
    await secondDevice.goto(base + "/messages?peer=" + bid);
    await secondDevice.locator(".imBubble").getByText(originalText.text, { exact: true }).waitFor();
    await textRow.getByRole("button", { name: /消息操作/ }).click();
    await a.getByRole("menuitem", { name: /多选/ }).click();
    await a.getByRole("menuitem", { name: /多选/ }).waitFor({ state: "hidden" });
    await imageRow.getByRole("checkbox").check();
    await a
      .locator(".imSelectionBar")
      .getByRole("button", { name: /删\s*除/ })
      .click();
    await a
      .locator(".ant-modal-confirm")
      .getByRole("button", { name: /删\s*除/ })
      .click();
    await textRow.waitFor({ state: "hidden" });
    await secondDevice
      .locator(".imBubble")
      .getByText(originalText.text, { exact: true })
      .waitFor({ state: "hidden" });
    assert(
      !(await ok(a, path + "/messages")).some((m) => m.id === originalText.id || m.id === image.id),
    );
    assert((await ok(b, path + "/messages")).some((m) => m.id === originalText.id));
    assert.equal((await api(a, image.imageUrl.replace("/api", ""))).status(), 404);
    assert.equal((await api(b, image.imageUrl.replace("/api", ""))).status(), 200);
    assert.equal((await api(admin, forwarded[1].imageUrl.replace("/api", ""))).status(), 200);
    assert.equal((await api(admin, details[1].imageUrl.replace("/api", ""))).status(), 200);
    assert.equal(
      (await ok(a, path + "/messages?search=" + encodeURIComponent(originalText.text))).length,
      0,
    );
    await secondDevice.context().close();
    await a.goto(base + "/messages?group=" + groupId);
    console.log("PASS 批量个人删除、同账号多设备同步、搜索与附件权限");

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
