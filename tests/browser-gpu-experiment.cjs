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
  for (let i = 0; i < 160; i++) {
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
      const p = await browser.newPage({
        viewport: { width: 1450, height: 1100 },
        timezoneId: "America/Los_Angeles",
      });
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
    async function write(p, url, body, headers = {}) {
      const csrf = (await p.context().cookies()).find((c) => c.name === "rh_csrf").value;
      return p.request.post(backend + url, {
        headers: { Origin: base, "X-CSRF-Token": csrf, ...headers },
        data: body,
      });
    }
    async function control(command) {
      fs.writeFileSync(path.join(temp, command + ".request"), "run");
      await until(() => fs.existsSync(path.join(temp, command + ".done")));
    }
    async function currentList(p) {
      return await (await p.request.get(backend + "/api/reservations")).json();
    }
    owner = await page();
    admin = await page();
    await login(owner, process.env.M5_OWNER);
    await login(admin, process.env.M5_ADMIN);
    await owner.goto(base + "/resources?tab=slots");
    await owner.getByRole("heading", { name: "预约一次完整实验", exact: true }).waitFor();
    await until(
      async () => !(await owner.getByRole("button", { name: "提交整段预约" }).isDisabled()),
    );
    assert.equal(await owner.locator(".gpuSlotGrid").count(), 0);
    const tomorrow = new Date(Date.now() + 86400000).toLocaleDateString("en-CA", {
        timeZone: "Asia/Shanghai",
      }),
      night = new Date(tomorrow + "T22:00:00+08:00").toISOString();
    const end10 = new Date(Date.parse(night) + 36000000).toISOString();
    await owner.getByLabel("实验名称", { exact: true }).fill("10小时跨夜消融实验");
    await owner.getByLabel("预计运行小时", { exact: true }).fill("10");
    await owner.getByLabel("预计运行小时", { exact: true }).press("Tab");
    const start = owner.getByLabel("实验开始时间", { exact: true });
    await start.fill(tomorrow + " 22:00");
    await start.press("Enter");
    await owner.getByLabel("实验名称", { exact: true }).click();
    await until(
      async () => !(await owner.getByRole("button", { name: "提交整段预约" }).isDisabled()),
    );
    await owner.screenshot({
      path: path.join(root, "docs/images/gpu-experiment-desktop.png"),
      fullPage: true,
      animations: "disabled",
    });
    await owner.setViewportSize({ width: 390, height: 844 });
    await owner.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await owner.screenshot({
      path: path.join(root, "docs/images/gpu-experiment-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    await owner.setViewportSize({ width: 1450, height: 1100 });
    await owner.getByRole("button", { name: "提交整段预约" }).click();
    const dialog = owner.getByRole("dialog", { name: "确认这次实验预约" });
    await dialog.getByText(/10 小时/).waitFor();
    await dialog.getByRole("button", { name: "确认整段预约" }).click();
    await owner.getByText("预约成功", { exact: true }).waitFor();
    let list = await currentList(owner);
    assert.equal(list.length, 1);
    let booking = list[0];
    assert.equal(Date.parse(booking.start_at), Date.parse(night));
    assert.equal(Date.parse(booking.end_at), Date.parse(end10));
    assert.equal(booking.duration_hours, 10);
    let row = owner.getByRole("row").filter({ hasText: "10小时跨夜消融实验" });
    await row.getByRole("button", { name: /续\s*约/ }).click();
    let ext = owner.getByRole("dialog", { name: "延长这次实验预约" });
    await ext.getByLabel("续约小时", { exact: true }).fill("2");
    await ext.getByRole("button", { name: "确认续约" }).click();
    await row.getByText(/12 小时/).waitFor();
    list = await currentList(owner);
    assert.equal(list.length, 1);
    booking = list[0];
    assert.equal(booking.duration_hours, 12);
    const conflictStart = booking.end_at,
      conflictEnd = new Date(Date.parse(conflictStart) + 7200000).toISOString();
    let r = await write(
      admin,
      "/api/reservations",
      {
        deviceId: booking.device_id,
        from: conflictStart,
        to: conflictEnd,
        purpose: "续约冲突夹具",
      },
      { "Idempotency-Key": crypto.randomUUID() },
    );
    assert.equal(r.status(), 202);
    let conflict = (await r.json()).id;
    await until(
      async () =>
        (await (await admin.request.get(backend + "/api/reservations/" + conflict)).json())
          .status === "CONFIRMED",
    );
    await row.getByRole("button", { name: /续\s*约/ }).click();
    ext = owner.getByRole("dialog", { name: "延长这次实验预约" });
    await ext.getByLabel("续约小时", { exact: true }).fill("2");
    const response = owner.waitForResponse(
      (r) => r.url().endsWith("/extend") && r.request().method() === "POST",
    );
    await ext.getByRole("button", { name: "确认续约" }).click();
    assert.equal((await response).status(), 409);
    await ext.getByRole("button", { name: /返\s*回/ }).click();
    assert.equal((await currentList(owner))[0].duration_hours, 12);
    await row.getByRole("button", { name: "取消预约", exact: true }).click();
    await owner.getByRole("button", { name: "确认取消" }).click();
    await owner.getByText("已取消", { exact: true }).waitFor();
    await write(admin, "/api/reservations/" + conflict + "/cancel", {});
    r = await write(
      admin,
      "/api/reservations",
      { deviceId: booking.device_id, from: night, to: end10, purpose: "其他用户长实验" },
      { "Idempotency-Key": crypto.randomUUID() },
    );
    assert.equal(r.status(), 202);
    const blocking = (await r.json()).id;
    await until(
      async () =>
        (await (await admin.request.get(backend + "/api/reservations/" + blocking)).json())
          .status === "CONFIRMED",
    );
    await owner.goto(base + "/resources?tab=slots");
    await owner.getByRole("heading", { name: "预约一次完整实验", exact: true }).waitFor();
    await until(
      async () => !(await owner.getByRole("button", { name: "提交整段预约" }).isDisabled()),
    );
    await owner.getByLabel("预计运行小时", { exact: true }).fill("10");
    await owner.getByLabel("预计运行小时", { exact: true }).press("Tab");
    await owner.getByLabel("实验开始时间", { exact: true }).fill(tomorrow + " 22:00");
    await owner.getByLabel("实验开始时间", { exact: true }).press("Enter");
    await owner.getByLabel("实验名称", { exact: true }).click();
    await owner.getByText("换一个可用方案", { exact: true }).waitFor();
    assert.equal(await owner.getByRole("button", { name: "提交整段预约" }).isDisabled(), true);
    await owner.locator(".experimentAlternatives").getByRole("button").first().click();
    await until(
      async () => !(await owner.getByRole("button", { name: "提交整段预约" }).isDisabled()),
    );
    await control("restart");
    await owner.reload();
    await owner.getByRole("tab", { name: "我的预约", exact: true }).click();
    await owner.getByText("已取消", { exact: true }).waitFor();
    await control("current-booking");
    await owner.getByRole("button", { name: "刷新", exact: true }).click();
    row = owner.getByRole("row").filter({ hasText: "进行中的12小时实验" });
    await row.getByRole("button", { name: "开始使用", exact: true }).click();
    await row.getByText("使用中", { exact: true }).waitFor();
    await row.getByRole("button", { name: "结束并释放", exact: true }).click();
    await owner
      .getByRole("dialog", { name: "结束使用并释放剩余预约？" })
      .getByRole("button", { name: "结束并释放", exact: true })
      .click();
    await row.getByText("已结束", { exact: true }).waitFor();
    await row.getByText(/实际结束/).waitFor();
    await owner.locator(".ant-message-notice").last().waitFor({ state: "hidden" });
    await owner.screenshot({
      path: path.join(root, "docs/images/gpu-experiment-bookings.png"),
      fullPage: true,
      animations: "disabled",
    });
    assert.equal(
      (await write(owner, "/api/admin/gpu-scenario", { scenario: "RELEASE" })).status(),
      403,
    );
    assert.deepEqual(errors, []);
    fs.writeFileSync(
      path.join(temp, "browser-result.json"),
      JSON.stringify({
        continuousExperimentBooking: true,
        crossMidnightTenHours: true,
        oneRecord: true,
        extendToTwelveHours: true,
        extensionConflictKeepsOriginal: true,
        alternativeGpuSuggestions: true,
        earlyFinishReleasesFuture: true,
        restartPersistence: true,
        mobile390: true,
        siteTimezoneVerifiedWithPacificBrowser: true,
        pageErrors: errors,
      }),
    );
    console.log(
      "PASS Chrome continuous GPU experiment: 10h overnight, extension, conflict alternatives, early finish, persistence, mobile and timezone",
    );
  } catch (e) {
    for (const [name, p] of [
      ["admin", admin],
      ["owner", owner],
    ])
      if (p)
        await p
          .screenshot({
            path: path.join(root, ".run", "gpu-experiment-failure-" + name + ".png"),
            fullPage: true,
          })
          .catch(() => {});
    throw e;
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e.message);
  process.exitCode = 1;
});
