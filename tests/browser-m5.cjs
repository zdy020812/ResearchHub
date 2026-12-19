const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  base = "http://127.0.0.1:5174",
  backend = process.env.M5_BACKEND,
  temp = process.env.M5_TEMP;
if (!backend || !temp) throw new Error("Run tests/m5_acceptance.py");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(fn) {
  for (let i = 0; i < 150; i++) {
    const r = await fn();
    if (r) return r;
    await sleep(200);
  }
  throw new Error("fixture timeout");
}
(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true });
  const errors = [];
  let admin, owner;
  try {
    async function page() {
      const p = await browser.newPage({ viewport: { width: 1450, height: 1100 } });
      p.on("pageerror", (e) => errors.push(e.message));
      await p.route("**/api/**", async (route) => {
        const u = new URL(route.request().url());
        if (u.origin !== base) return route.continue();
        try {
          const r = await route.fetch({ url: backend + u.pathname + u.search });
          await route.fulfill({ response: r });
        } catch {
          await route.abort("connectionrefused").catch(() => {});
        }
      });
      return p;
    }
    async function login(p, email) {
      await p.goto(base + "/login");
      await p.getByPlaceholder("name@lab.edu").fill(email);
      await p.getByPlaceholder("请输入密码", { exact: true }).fill(process.env.M5_PASSWORD);
      await p.getByRole("button", { name: "进入工作台" }).click();
      await p.waitForURL("**/dashboard");
    }
    async function write(p, url, body) {
      const csrf = (await p.context().cookies()).find((c) => c.name === "rh_csrf").value;
      return p.request.post(backend + url, {
        headers: { Origin: base, "X-CSRF-Token": csrf },
        data: body,
      });
    }
    async function control(command) {
      fs.writeFileSync(path.join(temp, command + ".request"), "run");
      await until(() => fs.existsSync(path.join(temp, command + ".done")));
    }
    async function scenario(value) {
      assert.equal(
        (await write(admin, "/api/admin/gpu-scenario", { scenario: value })).status(),
        200,
      );
      await until(async () => {
        const data = (
          await (await admin.request.get(backend + "/api/resources/gpus")).json()
        ).filter((g) => g.source === "MOCK");
        return (
          data.length === 5 &&
          data.every((g) => g.fresh) &&
          data.every((g) => value !== "CONFLICT" || g.memory_used_mib > 23000)
        );
      });
    }
    admin = await page();
    owner = await page();
    await login(admin, process.env.M5_ADMIN);
    await login(owner, process.env.M5_OWNER);
    await owner.goto(base + "/resources");
    await owner.getByRole("heading", { name: "算力中心", exact: true }).waitFor();
    await owner.getByText("模拟数据 · 一台服务器，五张 RTX 5090", { exact: true }).waitFor();
    await until(async () => {
      await owner.getByRole("button", { name: "刷新", exact: true }).click();
      return (await owner.locator(".gpuCard").count()) === 5;
    });
    assert.equal((await owner.request.get(backend + "/api/admin/reservations")).status(), 403);
    assert.equal(
      (await write(owner, "/api/admin/gpu-scenario", { scenario: "RELEASE" })).status(),
      403,
    );
    await owner.locator(".gpuCard").first().getByRole("button", { name: "预约这张显卡" }).click();
    await owner.getByRole("button", { name: "提交整段预约", exact: true }).click();
    await owner.getByRole("button", { name: "确认整段预约", exact: true }).click();
    await owner.getByRole("tab", { name: /我的预约/ }).click();
    await owner.getByText("预约成功", { exact: true }).first().waitFor();
    const mine = await (await owner.request.get(backend + "/api/reservations")).json();
    const booking = mine.find((b) => b.gpu_index === 0);
    assert.ok(booking);
    await owner.reload();
    await owner.getByText("预约成功", { exact: true }).first().waitFor();
    await scenario("CONFLICT");
    await owner.getByRole("button", { name: "刷新", exact: true }).click();
    await owner
      .getByRole("row")
      .filter({ hasText: "GPU 0" })
      .getByRole("button", { name: "核验占用" })
      .click();
    await owner.getByText(/检测到占用；显存/).waitFor();
    await owner.locator(".ant-modal-confirm .ant-btn-primary").click();
    assert.equal(
      (await (await owner.request.get(backend + "/api/reservations/" + booking.id)).json()).status,
      "CONFIRMED",
    );
    await owner
      .getByRole("row")
      .filter({ hasText: "GPU 0" })
      .getByRole("button", { name: "取消预约", exact: true })
      .click();
    await owner.getByRole("button", { name: "确认取消", exact: true }).click();
    await owner.getByText("已取消", { exact: true }).waitFor();
    assert.equal(
      (await write(owner, "/api/reservations/" + booking.id + "/cancel", {})).status(),
      200,
    );
    await admin.goto(base + "/admin/gpus");
    await admin.getByRole("tab", { name: "GPU 管理" }).waitFor();
    await admin.getByRole("button", { name: "登记真实服务器" }).click();
    let dialog = admin.getByRole("dialog", { name: "登记真实服务器" });
    await dialog.getByLabel("服务器标识", { exact: true }).fill("browser-real");
    await dialog.getByLabel("服务器名称", { exact: true }).fill("待接入真实服务器");
    await dialog.getByRole("button", { name: /保\s*存/ }).click();
    await dialog.waitFor({ state: "hidden" });
    await admin.getByRole("button", { name: "添加真实显卡" }).click();
    dialog = admin.getByRole("dialog", { name: "添加真实显卡" });
    await dialog.getByLabel("GPU UUID", { exact: true }).fill("GPU-REAL-BROWSER-00000001");
    await dialog.getByRole("button", { name: /保\s*存/ }).click();
    await dialog.waitFor({ state: "hidden" });
    await admin
      .getByRole("row")
      .filter({ hasText: "GPU-REAL-BROWSER" })
      .getByText("真实设备", { exact: true })
      .waitFor();
    // 页面通过同一设备选择发布时段，已存在时段不重复生成。
    await admin.getByRole("button", { name: "发布开放时间", exact: true }).click();
    dialog = admin.getByRole("dialog", { name: "发布开放时间" });
    const inputs = dialog.locator(".ant-picker-input input");
    const tomorrow = new Date(Date.now() + 86400000).toLocaleDateString("en-CA", {
      timeZone: "Asia/Shanghai",
    });
    await inputs.nth(0).fill(tomorrow + " 12:00");
    await inputs.nth(0).press("Enter");
    await inputs.nth(1).fill(tomorrow + " 13:00");
    await inputs.nth(1).press("Enter");
    await dialog.getByRole("button", { name: /保\s*存/ }).click();
    await dialog.waitFor({ state: "hidden" });
    // 只对演示设备停止上报；真实设备仍为未知。
    assert.equal(
      (await write(admin, "/api/admin/gpu-scenario", { scenario: "PARTIAL_LOSS" })).status(),
      200,
    );
    await sleep(6000);
    await control("age-card");
    await owner.goto(base + "/resources");
    await owner.getByRole("button", { name: "刷新", exact: true }).click();
    await owner
      .locator(".gpuCard")
      .filter({ hasText: "GPU 3" })
      .getByText("状态未知", { exact: true })
      .waitFor();
    assert.equal(
      (await write(admin, "/api/admin/gpu-scenario", { scenario: "OFFLINE" })).status(),
      200,
    );
    await control("age-all");
    await owner.getByRole("button", { name: "刷新", exact: true }).click();
    await until(
      async () =>
        (await owner.locator(".gpuCard .ant-tag").filter({ hasText: "状态未知" }).count()) === 6,
    );
    await scenario("RELEASE");
    await sleep(11000);
    await control("remove-real");
    await owner.getByRole("button", { name: "刷新", exact: true }).click();
    await owner.getByRole("img", { name: "历史显存与利用率曲线" }).waitFor();
    await owner.screenshot({
      path: path.join(root, "docs/images/m5-gpus-desktop.png"),
      fullPage: true,
    });
    await control("restart");
    await owner.reload();
    await owner.getByRole("tab", { name: /我的预约/ }).click();
    await owner.getByText("已取消", { exact: true }).waitFor();
    await control("current-booking");
    await owner.getByRole("button", { name: "刷新", exact: true }).click();
    const current = owner.getByRole("row").filter({ hasText: "GPU 2" });
    await current.getByRole("button", { name: "开始使用", exact: true }).click();
    await current.getByText("使用中", { exact: true }).waitFor();
    await current.getByRole("button", { name: "结束并释放", exact: true }).click();
    await owner
      .getByRole("dialog", { name: "结束使用并释放剩余预约？" })
      .getByRole("button", { name: "结束并释放", exact: true })
      .click();
    await current.getByText("按计划使用", { exact: true }).waitFor();
    await owner.locator(".ant-message-notice").last().waitFor({ state: "hidden" });
    await owner.screenshot({
      path: path.join(root, "docs/images/m5-bookings.png"),
      fullPage: true,
      animations: "disabled",
    });
    await owner.getByRole("tab", { name: "GPU 状态", exact: true }).click();
    await owner.setViewportSize({ width: 390, height: 844 });
    await owner.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await owner.getByRole("tab", { name: "GPU 状态", exact: true }).waitFor({ state: "visible" });
    await owner.screenshot({
      path: path.join(root, "docs/images/m5-gpus-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    assert.deepEqual(errors, []);
    fs.writeFileSync(
      path.join(temp, "browser-result.json"),
      JSON.stringify({
        fiveGpuCards: true,
        sourceLabels: true,
        historySvg: true,
        bookingConfirmed: true,
        conflictDoesNotCancelBooking: true,
        cancelIdempotent: true,
        adminRegistrationAndPublication: true,
        partialLoss: true,
        offlineAndRecovery: true,
        restartPersistence: true,
        usageCompletion: true,
        currentUsageIsIsolatedFixture: true,
        mobile390: true,
        pageErrors: errors,
      }),
    );
    console.log(
      "PASS Chrome M5 five GPU scenarios, reservation, conflict, cancellation, admin, persistence, usage and mobile",
    );
  } catch (e) {
    for (const [name, p] of [
      ["admin", admin],
      ["owner", owner],
    ])
      if (p)
        await p
          .screenshot({
            path: path.join(root, ".run", "m5-failure-" + name + ".png"),
            fullPage: true,
          })
          .catch(() => {});
    throw e;
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
