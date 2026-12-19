const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  base = process.env.M6_FRONTEND,
  backend = process.env.M6_BACKEND,
  temp = process.env.M6_TEMP;
if (!base || !backend || !temp)
  throw new Error("Use M6_BROWSER_SCRIPT=browser-attendance.cjs tests/m6_acceptance.py");
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
async function until(fn) {
  for (let n = 0; n < 150; n++) {
    if (await fn()) return;
    await sleep(150);
  }
  throw new Error("Attendance acceptance timed out");
}
(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true }),
    errors = [],
    external = [];
  let alice, bob, admin;
  try {
    async function page(allowed = true) {
      const p = await browser.newPage({
        viewport: { width: 1450, height: 1050 },
        timezoneId: "America/Los_Angeles",
        geolocation: { latitude: 31.2304, longitude: 121.4737, accuracy: 18.5 },
        permissions: allowed ? ["geolocation"] : [],
      });
      if (!allowed) await p.context().grantPermissions([], { origin: base });
      p.on("pageerror", (error) => errors.push(error.message));
      p.on("request", (r) => {
        if (
          !r.url().startsWith(base) &&
          !r.url().startsWith("data:") &&
          !r.url().startsWith("blob:")
        )
          external.push(r.url());
      });
      return p;
    }
    async function login(p, email) {
      await p.goto(base + "/login");
      await p.getByPlaceholder("name@lab.edu").fill(email);
      await p.getByPlaceholder("请输入密码", { exact: true }).fill(process.env.M6_PASSWORD);
      await p.getByRole("button", { name: "进入工作台" }).click();
      await p.waitForURL("**/dashboard");
    }
    async function api(p, url, method = "GET", data, extra = {}) {
      const csrf = (await p.context().cookies()).find((c) => c.name === "rh_csrf")?.value;
      return p.request.fetch(backend + "/api" + url, {
        method,
        headers: { Origin: base, "X-CSRF-Token": csrf, ...extra },
        ...(data !== undefined ? { data } : {}),
      });
    }
    async function get(p, url) {
      const response = await api(p, url);
      assert.equal(response.status(), 200, await response.text());
      return response.json();
    }
    async function punch(p, action, reason) {
      await p.getByRole("button", { name: action, exact: true }).click();
      const modal = p.getByRole("dialog", { name: "确认" + action, exact: true });
      await modal.getByText(reason ? "未获得定位" : "已记录定位", { exact: true }).waitFor();
      if (reason) {
        assert.equal(
          await modal.getByRole("button", { name: "确认" + action, exact: true }).isDisabled(),
          true,
        );
        await modal.getByLabel("定位失败原因", { exact: true }).fill(reason);
      }
      await modal
        .getByRole("checkbox", { name: "我同意记录此次定位或定位失败原因，供本人及管理员查看" })
        .check();
      await modal.getByRole("button", { name: "确认" + action, exact: true }).click();
      await modal.waitFor({ state: "hidden" });
      await p
        .getByRole("button", { name: action === "签到" ? "签退" : "签到", exact: true })
        .waitFor();
    }
    alice = await page();
    bob = await page(false);
    admin = await page();
    await login(alice, process.env.M6_ALICE);
    await login(bob, process.env.M6_BOB);
    await login(admin, process.env.M6_ADMIN);
    const aliceId = (await get(alice, "/me")).id,
      bobId = (await get(bob, "/me")).id;
    await alice.goto(base + "/attendance");
    await alice.getByRole("heading", { name: "我的打卡", exact: true }).waitFor();
    await punch(alice, "签到");
    let current = await get(alice, "/attendance/me");
    assert.equal(current.state, "IN");
    const first = current.activeSession.id;
    assert.equal(current.sessions[0].checkIn.location.latitude, 31.2304);
    assert.equal(current.sessions[0].checkIn.location.accuracyM, 18.5);
    await sleep(1200);
    await punch(alice, "签退");
    await punch(alice, "签到");
    await sleep(1200);
    await punch(alice, "签退");
    current = await get(alice, "/attendance/me");
    assert.equal(current.state, "OUT");
    assert.equal(current.sessions.length, 2);
    assert(current.totalMillis >= 2400);
    assert(
      Math.abs(current.totalMillis - current.sessions.reduce((sum, s) => sum + s.dayMillis, 0)) <=
        current.sessions.length,
    );
    /* Per-segment milliseconds truncate sub-millisecond precision. */ assert.equal(
      current.version,
      4,
    );
    await punch(alice, "签到");
    current = await get(alice, "/attendance/me");
    const ongoing = current.activeSession.id;
    assert.notEqual(ongoing, first);
    await alice.reload();
    await alice.getByRole("button", { name: "签退", exact: true }).waitFor();
    await until(async () => Number((await get(alice, "/attendance/me")).runningMillis) > 0);
    await alice.screenshot({
      path: path.join(root, "docs/images/attendance-member-desktop.png"),
      fullPage: true,
      animations: "disabled",
    });
    await alice.setViewportSize({ width: 390, height: 844 });
    await alice.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await alice.screenshot({
      path: path.join(root, "docs/images/attendance-member-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    await alice.setViewportSize({ width: 1450, height: 1050 });
    await bob.goto(base + "/attendance");
    assert.equal(
      await bob.evaluate(() =>
        navigator.permissions.query({ name: "geolocation" }).then((value) => value.state),
      ),
      "denied",
    );
    await punch(bob, "签到", "设备拒绝定位授权，按实际情况登记");
    await punch(bob, "签退", "室内定位不可用，结束本段打卡");
    const bobData = await get(bob, "/attendance/me");
    assert.equal(bobData.sessions.length, 1);
    assert.equal(bobData.sessions[0].checkIn.location.status, "UNAVAILABLE");
    assert.equal(bobData.sessions[0].checkIn.location.latitude, null);
    assert.equal(bobData.sessions[0].checkOut.location.reason, "室内定位不可用，结束本段打卡");
    assert.equal((await api(bob, "/admin/attendance/members/" + aliceId)).status(), 403);
    const own = await get(bob, "/attendance/me?userId=" + aliceId);
    assert.equal(own.sessions[0].checkIn.location.status, "UNAVAILABLE");
    assert(!JSON.stringify(await get(bob, "/community/members/" + aliceId)).includes("latitude"));
    await admin.goto(base + "/admin/attendance");
    await admin.getByRole("heading", { name: "打卡管理", exact: true }).waitFor();
    const filter = admin.getByLabel("搜索打卡成员", { exact: true });
    await filter.fill("研究员 Alice");
    await filter.press("Enter");
    let row = admin.getByRole("row").filter({ hasText: process.env.M6_ALICE });
    await row.getByText("签到中", { exact: true }).waitFor();
    await row.getByText(/31.2304000/).waitFor();
    await row.getByRole("button", { name: "查看研究员 Alice时间线", exact: true }).click();
    let drawer = admin.locator(".ant-drawer-open");
    await drawer.getByText(/本日累计/).waitFor();
    await until(async () => (await drawer.locator(".attendanceTimeline .ant-card").count()) === 3);
    assert.equal(await drawer.getByText("已记录定位", { exact: true }).count(), 5);
    await admin.screenshot({
      path: path.join(root, "docs/images/attendance-admin-desktop.png"),
      fullPage: true,
      animations: "disabled",
    });
    await drawer.locator(".ant-drawer-close").click();
    await admin.locator(".ant-drawer-open").waitFor({ state: "hidden" });
    await filter.fill("研究员 Bob");
    await filter.press("Enter");
    row = admin.getByRole("row").filter({ hasText: process.env.M6_BOB });
    await row.getByText("未获得定位", { exact: true }).waitFor();
    await row.getByRole("button", { name: "查看研究员 Bob时间线", exact: true }).click();
    drawer = admin.locator(".ant-drawer-open");
    await drawer.getByText("设备拒绝定位授权，按实际情况登记", { exact: true }).waitFor();
    await drawer.getByText("室内定位不可用，结束本段打卡", { exact: true }).waitFor();
    await drawer.locator(".ant-drawer-close").click();
    await admin.setViewportSize({ width: 390, height: 844 });
    await admin.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await admin.screenshot({
      path: path.join(root, "docs/images/attendance-admin-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    await admin.setViewportSize({ width: 1450, height: 1050 });
    fs.writeFileSync(path.join(temp, "restart.request"), "restart");
    await until(() => fs.existsSync(path.join(temp, "restart.done")));
    current = await get(alice, "/attendance/me");
    assert.equal(current.activeSession.id, ongoing);
    assert.equal(current.state, "IN");
    await alice.reload();
    await punch(alice, "签退");
    current = await get(alice, "/attendance/me");
    assert.equal(current.state, "OUT");
    assert.equal(current.sessions.length, 3);
    assert(
      Math.abs(current.totalMillis - current.sessions.reduce((sum, s) => sum + s.dayMillis, 0)) <=
        current.sessions.length,
    ); /* Per-segment milliseconds truncate sub-millisecond precision. */
    // Real multipart bytes through the HTTP proxy; valid noisy PNG exceeds the old 5 MiB limit.
    const photo = fs.readFileSync(path.join(temp, "photo-7mb.png"));
    assert(photo.length > 5 * 1024 * 1024 && photo.length < 10 * 1024 * 1024);
    await alice.goto(base + "/community");
    await alice.getByRole("button", { name: "写笔记", exact: true }).click();
    const editor = alice.getByRole("dialog", { name: "写一篇科研笔记", exact: true });
    const uploaded = alice.waitForResponse(
      (r) => r.url().endsWith("/api/community/images") && r.request().method() === "POST",
    );
    await editor.locator("input[type=file]").setInputFiles(path.join(temp, "photo-7mb.png"));
    await alice
      .getByRole("dialog", { name: "编辑笔记图片", exact: true })
      .getByRole("button", { name: "确认并上传", exact: true })
      .click();
    assert.equal((await uploaded).status(), 201);
    await until(async () =>
      (await editor.getByLabel("笔记正文", { exact: true }).inputValue()).includes(
        "/api/community/images/",
      ),
    );
    const csrf = (await alice.context().cookies()).find((c) => c.name === "rh_csrf").value;
    const exact = Buffer.concat([photo, Buffer.alloc(10 * 1024 * 1024 - photo.length)]);
    let response = await alice.request.post(backend + "/api/community/images", {
      headers: { Origin: base, "X-CSRF-Token": csrf },
      multipart: { file: { name: "exact-10mb.png", mimeType: "image/png", buffer: exact } },
    });
    assert.equal(response.status(), 201, await response.text());
    response = await alice.request.post(backend + "/api/community/images", {
      headers: { Origin: base, "X-CSRF-Token": csrf },
      multipart: {
        file: {
          name: "above-10mb.png",
          mimeType: "image/png",
          buffer: Buffer.concat([exact, Buffer.from([0])]),
        },
      },
    });
    assert.equal(response.status(), 400);
    assert((await response.json()).message.includes("10MB"));
    assert.deepEqual(errors, []);
    assert.deepEqual(external, []);
    fs.writeFileSync(
      path.join(temp, "browser-result.json"),
      JSON.stringify({
        repeatedInOut: true,
        checkedInCanOnlyCheckout: true,
        threeSegmentsAndDailySum: true,
        serverTimeAndDeviceAccuracy: true,
        permissionDeniedWithReason: true,
        adminMemberTimelineAndLocations: true,
        memberPrivacy: true,
        restartKeepsOpenSession: true,
        mobile390: true,
        pacificTimezone: true,
        realPngAboveFiveMiBAccepted: true,
        exactTenMiBAccepted: true,
        aboveTenMiBRejected: true,
        photoBytes: photo.length,
        pageErrors: errors,
      }),
    );
    console.log(
      "PASS attendance: repeat in/out, timeline, daily sum, location consent/fallback, admin, privacy, restart, mobile; real >5 MiB and exact10 MiB image upload",
    );
  } catch (error) {
    for (const [name, p] of [
      ["alice", alice],
      ["bob", bob],
      ["admin", admin],
    ])
      if (p)
        await p
          .screenshot({
            path: path.join(root, ".run", "attendance-failure-" + name + ".png"),
            fullPage: true,
          })
          .catch(() => {});
    throw error;
  } finally {
    await browser.close();
  }
})().catch((error) => {
  console.error(error.stack || error);
  process.exitCode = 1;
});
