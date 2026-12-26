/** 隔离的双人及三人通话录制验收，使用 Chromium 模拟麦克风和摄像头。 */
const { chromium } = require("../frontend/node_modules/playwright");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const base = process.env.IM_FRONTEND;
const backend = process.env.IM_BACKEND;
const suffix = process.env.IM_SUFFIX;
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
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
      const friend = await ok(a, "/im/friends/" + id + "/request", "POST", { message: "录制验收" });
      await ok(page, "/im/friends/" + aid + "/respond", "POST", {
        accept: true,
        revision: friend.revision,
      });
    }
    const group = await ok(a, "/im/groups", "POST", {
      clientKey: crypto.randomUUID(),
      name: "录制验收群 " + suffix,
      remark: "",
      memberIds: [bid, cid],
    });
    const groupId = group.id;
    for (const voice of [true, false])
      for (const groupCall of [false, true]) {
        const pages = groupCall ? [a, b, c] : [a, b];
        const click = (p, name) => p.getByRole("button", { name }).last().click();
        for (const p of pages) {
          p.on("pageerror", (err) => console.log(err.message.slice(0, 100)));
          p.on("response", (r) => {
            if (r.status() >= 400) console.log(new URL(r.url()).pathname, r.status());
          });
          await p.goto(
            base +
              (groupCall
                ? "/messages?group=" + groupId
                : "/messages?peer=" + (p === a ? bid : aid)),
          );
        }
        await a
          .locator(".imChatHead")
          .getByRole("button", { name: voice ? /语音通话/ : /视频通话/ })
          .click();
        if (groupCall) {
          await a.getByRole("checkbox", { name: "全选" }).check();
          await click(a, /发起通话/);
        }
        for (const p of pages.slice(1))
          await click(p, voice ? (groupCall ? /加入通话/ : /接\s*听/) : /视频接听/);
        await sleep(4000);
        console.log("joined", pages.length);
        if (voice) {
          let uploads = 0;
          a.on("request", (req) => {
            if (req.method() === "POST" && req.url().includes("/recordings/")) uploads++;
          });
          await click(a, /^录\s*制$/);
          await click(a, /仅录音/);
          await click(b, /拒\s*绝/);
          await a.getByRole("button", { name: /^录\s*制$/ }).waitFor();
          console.log("PASS 拒绝");
          await click(a, /^录\s*制$/);
          await click(a, /仅录音/);
          for (const p of pages.slice(1)) await click(p, /同\s*意/);
          await a
            .getByText(/🔴.*停止/)
            .first()
            .waitFor();
          await sleep(3100);
          await click(a, /挂\s*断/);
          const save = a.getByRole("dialog", { name: "保存通话录制" });
          assert(!(await save.getByRole("checkbox").isChecked()));
          const dl = a.waitForEvent("download");
          await click(a, /保存到本机/);
          const data = fs.readFileSync(await (await dl).path());
          await sleep(800);
          assert.equal(uploads, 0);
          assert(data.length > 5000);
          console.log("PASS 本地保存", data.length, "上传次数", uploads);
          if (groupCall) await click(b, /挂\s*断/);
          continue;
        }
        for (const video of [false, true]) {
          await click(a, /^录\s*制$/);
          await click(a, video ? /录制画面/ : /仅录音/);
          for (const p of pages.slice(1)) await click(p, /同\s*意/);
          await a
            .getByText(/🔴.*停止/)
            .first()
            .waitFor();
          await sleep(4200);
          await click(a, /停止$/);
          const modal = a.getByRole("dialog", { name: "保存通话录制" });
          await modal.getByRole("checkbox").check();
          const dl = a.waitForEvent("download");
          await click(a, /保存并分享/);
          const f = await (await dl).path();
          const bytes = fs.readFileSync(f);
          console.log("local", bytes.length);
          await modal.waitFor({ state: "hidden" });
          await sleep(1000);
          const link = b.getByText(/下载通话录制/).last();
          await link.waitFor();
          const remote = await b.request.get(base + (await link.getAttribute("href")));
          assert(bytes.equals(await remote.body()));
          const info = await b.evaluate(
            async (url) => {
              const data = await (await fetch(url)).arrayBuffer();
              const decoded = await new AudioContext().decodeAudioData(data.slice(0));
              const v = document.createElement("video");
              v.src = URL.createObjectURL(new Blob([data]));
              v.muted = true;
              await v.play();
              await new Promise((r) => setTimeout(r, 500));
              return [
                decoded.duration,
                decoded.getChannelData(0).some((x) => Math.abs(x) > 0.001),
                v.videoWidth,
              ];
            },
            await link.getAttribute("href"),
          );
          console.log("decoded", info);
          assert(info[0] > 2 && info[1] && !!info[2] === video);
        }
        await click(a, /挂\s*断/);
      }
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
