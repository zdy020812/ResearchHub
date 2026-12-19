// M3b Chrome 真实联调：SSE 断线、重试、取消、管理配额与移动端。
const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  cp = require("child_process"),
  crypto = require("crypto"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  env = { ...process.env };
for (const line of fs.readFileSync(path.join(root, ".env"), "utf8").split("\n")) {
  if (!line || line.startsWith("#")) continue;
  const i = line.indexOf("=");
  env[line.slice(0, i)] = line.slice(i + 1).replace(/^['"]|['"]$/g, "");
}
const suffix = crypto.randomUUID().slice(0, 8),
  ownerEmail = `m3-browser-user-${suffix}@example.org`,
  adminEmail = `m3-browser-admin-${suffix}@example.org`,
  password = "m3-browser-fixture-secret",
  prefix = env.REDIS_PREFIX || "researchhub:",
  base = "http://127.0.0.1:5174";
function sql(query) {
  return cp
    .execFileSync(
      process.env.MYSQL_CLI || "/usr/local/mysql/bin/mysql",
      [
        "-h",
        env.MYSQL_HOST,
        "-P",
        env.MYSQL_PORT,
        "-u",
        env.MYSQL_USERNAME,
        "-N",
        "researchhub",
        "-e",
        query,
      ],
      { env: { ...env, MYSQL_PWD: env.MYSQL_PASSWORD }, encoding: "utf8" },
    )
    .trim();
}
function rcli(...args) {
  return cp
    .execFileSync(
      process.env.REDIS_CLI || "/opt/homebrew/bin/redis-cli",
      ["-h", env.REDIS_HOST, "-p", env.REDIS_PORT, "-n", "6", "--raw", ...args],
      { env: { ...env, REDISCLI_AUTH: env.REDIS_PASSWORD }, encoding: "utf8" },
    )
    .trim();
}
function cleanup() {
  for (const email of [ownerEmail, adminEmail]) {
    const uid = sql(`SELECT id FROM app_user WHERE email='${email}'`);
    if (!uid) continue;
    const ids = new Set(
      sql(`SELECT id FROM ai_task WHERE user_id=${Number(uid)}`)
        .split("\n")
        .filter(Boolean),
    );
    // Stream 属于主服务，绝不删除整个 Stream；只移除属于本次明确任务 ID 的消息。
    if (rcli("TYPE", prefix + "stream:ai:tasks") === "stream") {
      const entries = JSON.parse(rcli("--json", "XRANGE", prefix + "stream:ai:tasks", "-", "+"));
      for (const [message, fields] of entries) {
        const index = fields.indexOf("taskId");
        if (index >= 0 && ids.has(fields[index + 1])) {
          rcli("XACK", prefix + "stream:ai:tasks", prefix + "ai-workers", message);
          rcli("XDEL", prefix + "stream:ai:tasks", message);
        }
      }
    }
    const outboxIds = sql(
      `SELECT id FROM ai_outbox WHERE task_id IN (SELECT id FROM ai_task WHERE user_id=${Number(uid)})`,
    )
      .split("\n")
      .filter(Boolean);
    for (const id of ids)
      rcli(
        "DEL",
        prefix + "stream:ai:events:" + id,
        prefix + "ai:reserve:" + id,
        prefix + "ai:lease:" + id,
      );
    if (outboxIds.length) rcli("DEL", ...outboxIds.map((id) => prefix + "ai:outbox:" + id));
    sql(
      `DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id=${Number(uid)});DELETE FROM quota_ledger WHERE user_id=${Number(uid)};DELETE FROM ai_task WHERE user_id=${Number(uid)};DELETE FROM ai_quota_day WHERE user_id=${Number(uid)};DELETE FROM audit_log WHERE actor_id=${Number(uid)} OR target_user_id=${Number(uid)};DELETE FROM app_user WHERE id=${Number(uid)}`,
    );
    const sessionSet = prefix + "auth:user:sessions:" + uid,
      tokens = rcli("SMEMBERS", sessionSet).split("\n").filter(Boolean);
    rcli(
      "DEL",
      sessionSet,
      ...tokens.map((t) => prefix + "auth:session:" + t),
      prefix + "rate:login:email:" + crypto.createHash("sha256").update(email).digest("hex"),
    );
    for (const pattern of [`${prefix}ai:quota:${uid}:*`, `${prefix}ai:idem:${uid}:*`]) {
      const keys = rcli("--scan", "--pattern", pattern).split("\n").filter(Boolean);
      if (keys.length) rcli("DEL", ...keys);
    }
  }
}
let browser;
const errors = [];
(async () => {
  try {
    const javaHome = cp
      .execFileSync("/usr/libexec/java_home", ["-v", "17"], { encoding: "utf8" })
      .trim();
    const log = fs.openSync(path.join(root, ".run/m3b-browser-fixtures.log"), "w");
    try {
      for (const email of [ownerEmail, adminEmail])
        cp.execFileSync(
          path.join(javaHome, "bin/java"),
          [
            "-jar",
            path.join(root, "backend/target/researchhub-backend-0.1.0.jar"),
            "--init-admin=" + email,
          ],
          {
            cwd: path.join(root, "backend"),
            env: { ...env, ADMIN_INIT_PASSWORD: password },
            stdio: ["ignore", log, log],
            timeout: 45000,
          },
        );
    } finally {
      fs.closeSync(log);
    }
    sql(`UPDATE app_user SET role=0 WHERE email='${ownerEmail}'`);
    browser = await chromium.launch({
      channel: process.env.BROWSER_CHANNEL || "chrome",
      headless: true,
    });
    const owner = await browser.newPage({ viewport: { width: 1440, height: 1000 } }),
      admin = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
    for (const page of [owner, admin]) page.on("pageerror", (e) => errors.push(e.message));
    async function login(page, email) {
      await page.goto(base + "/login");
      await page.getByPlaceholder("name@lab.edu").fill(email);
      await page.getByPlaceholder("请输入密码", { exact: true }).fill(password);
      await page.getByRole("button", { name: "进入工作台" }).click();
      await page.waitForURL("**/dashboard");
    }
    async function create(title, scenario = "正常完成", duration = 3) {
      await owner.getByRole("button", { name: /创建模拟任务/ }).click();
      const modal = owner.getByRole("dialog", { name: "创建模拟任务" });
      await modal.getByLabel("任务标题", { exact: true }).fill(title);
      await modal.getByLabel("任务输入", { exact: true }).fill("PRIVATE-M3B-" + suffix);
      await modal.getByLabel("演示时长（秒）", { exact: true }).fill(String(duration));
      if (scenario !== "正常完成") {
        await modal.getByLabel("模拟场景", { exact: true }).press("ArrowDown");
        await owner
          .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
          .getByText(scenario, { exact: true })
          .click();
      }
      const [response] = await Promise.all([
        owner.waitForResponse(
          (r) => r.url().endsWith("/api/ai/tasks") && r.request().method() === "POST",
        ),
        modal.getByRole("button", { name: "提交任务", exact: true }).click(),
      ]);
      assert.equal(response.status(), 202);
      await modal.waitFor({ state: "hidden" });
      return (await response.json()).task.id;
    }
    const details = () => owner.locator(".taskDetailDrawer");
    async function close() {
      await details().locator(".ant-drawer-close").click();
      await details().waitFor({ state: "hidden" });
    }
    await owner.addInitScript(() => {
      const original = window.fetch;
      const readers = new Set();
      window.fetch = function (resource, options = {}) {
        if (!String(resource).endsWith("/events")) return original.call(this, resource, options);
        const controller = new AbortController();
        readers.add(controller);
        options.signal?.addEventListener(
          "abort",
          () => {
            controller.abort();
            readers.delete(controller);
          },
          { once: true },
        );
        return original.call(this, resource, { ...options, signal: controller.signal });
      };
      // 主动中断真实 Fetch 流；仅离线仿真不保证 Chrome 关闭已建立的连接。
      window.__m3bBreakStream = () => {
        for (const reader of readers) reader.abort();
        readers.clear();
      };
    });
    await login(owner, ownerEmail);
    await owner.goto(base + "/tasks");
    await owner.getByText("执行服务在线", { exact: true }).waitFor();
    let creates = 0,
      cancels = 0;
    const streams = [];
    owner.on("request", (r) => {
      if (r.method() === "POST" && r.url().endsWith("/api/ai/tasks")) creates++;
      if (r.method() === "POST" && r.url().endsWith("/cancel")) cancels++;
      if (r.url().endsWith("/events")) streams.push(r.headers()["last-event-id"]);
    });
    const first = await create("断线恢复进度演示", "正常完成", 8);
    await details().getByText("实时进度已连接", { exact: true }).waitFor();
    await details().locator(".taskLiveOutput").waitFor();
    await owner.context().setOffline(true);
    await owner.evaluate(() => window.__m3bBreakStream());
    await owner.waitForTimeout(900);
    await owner.context().setOffline(false);
    await details()
      .getByRole("heading", { name: "模拟任务结果", exact: true })
      .waitFor({ timeout: 25000 });
    assert.equal(creates, 1);
    assert.equal(cancels, 0);
    assert.ok(streams.length >= 2 && streams.some(Boolean), "重连携带 Last-Event-ID");
    const output = await details().locator(".taskLiveOutput").innerText();
    for (const point of [10, 50, 85])
      assert.equal(output.split(`达到 ${point}%`).length - 1, 1, "重复增量不得渲染两次");
    await owner.screenshot({ path: path.join(root, "docs/images/m3b-live-result.png") });
    await close();
    await create("自动重试演示", "首次失败后恢复", 2);
    await details()
      .getByRole("heading", { name: "模拟任务结果", exact: true })
      .waitFor({ timeout: 25000 });
    await details().getByText("第 2 / 3 次尝试", { exact: true }).waitFor();
    await close();
    await create("人工重试演示", "模拟失败", 1);
    await details().getByText("模拟任务执行失败", { exact: true }).waitFor();
    await details().getByRole("button", { name: "重试任务", exact: true }).click();
    await details().getByText("第 2 / 3 次尝试", { exact: true }).waitFor();
    await details().getByText("模拟任务执行失败", { exact: true }).waitFor({ timeout: 20000 });
    await close();
    await owner.waitForFunction(
      () => document.querySelectorAll(".taskQuotaGrid strong")[1]?.textContent === "3",
    );
    const cancelId = await create("管理员取消演示", "正常完成", 15);
    await login(admin, adminEmail);
    await admin.goto(base + "/admin/tasks");
    await admin.getByRole("heading", { name: "任务运维", exact: true }).waitFor();
    const row = admin.getByRole("row").filter({ hasText: cancelId.slice(0, 8) });
    await row.getByRole("button", { name: /取\s*消/, exact: true }).click();
    await admin
      .getByRole("dialog", { name: "取消这项任务？" })
      .getByRole("button", { name: "确认取消", exact: true })
      .click();
    await details().getByText("任务已取消", { exact: true }).waitFor({ timeout: 15000 });
    assert.equal((await admin.request.get(base + "/api/ai/tasks/" + first)).status(), 404);
    assert.ok(!(await admin.locator("body").innerText()).includes("PRIVATE-M3B-" + suffix));
    await admin.getByText("用户任务额度配置", { exact: true }).click();
    await admin.getByPlaceholder("搜索昵称或邮箱").fill(ownerEmail);
    await admin.getByPlaceholder("搜索昵称或邮箱").press("Enter");
    const quotaRow = admin.getByRole("row").filter({ hasText: ownerEmail });
    await quotaRow.getByRole("button", { name: "调整额度" }).click();
    const modal = admin.getByRole("dialog", { name: "调整用户任务额度" });
    await modal.getByLabel("每日任务次数", { exact: true }).fill("2");
    await modal.getByLabel("用户同时运行上限", { exact: true }).fill("1");
    await modal.getByRole("button", { name: "保存配置" }).click();
    await modal.waitFor({ state: "hidden" });
    await owner.waitForFunction(
      () =>
        document.querySelectorAll(".taskQuotaGrid strong")[0]?.textContent === "2" &&
        document.querySelectorAll(".taskQuotaGrid strong")[1]?.textContent === "4" &&
        document.querySelectorAll(".taskQuotaGrid strong")[2]?.textContent === "0",
    );
    await admin.screenshot({ path: path.join(root, "docs/images/m3b-admin-quota.png") });
    await close();
    await owner.setViewportSize({ width: 390, height: 844 });
    await owner.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await owner.screenshot({
      path: path.join(root, "docs/images/m3b-task-mobile.png"),
      fullPage: true,
    });
    await admin.setViewportSize({ width: 390, height: 844 });
    await admin.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    assert.deepEqual(errors, []);
    console.log(
      "PASS: Chrome 实时 SSE/断网重连游标/增量去重/无新建或取消副作用/自动与人工重试/不重复计费/管理员取消及额度/私有隔离/390px 布局/无页面异常",
    );
  } catch (error) {
    if (browser)
      for (const [index, context] of browser.contexts().entries())
        for (const page of context.pages())
          await page
            .screenshot({ path: path.join(root, ".run/m3b-browser-error-" + index + ".png") })
            .catch(() => {});
    throw error;
  } finally {
    if (browser) await browser.close();
    cleanup();
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
