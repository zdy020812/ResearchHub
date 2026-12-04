// M3a 真实 Chrome + Java + Python Worker：临时账号，不发邮件，仅清理自身任务。
const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  cp = require("child_process"),
  crypto = require("crypto"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  env = { ...process.env };
for (const line of fs
  .readFileSync(path.join(root, ".env"), "utf8")
  .split("\n")) {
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
      const entries = JSON.parse(
        rcli("--json", "XRANGE", prefix + "stream:ai:tasks", "-", "+"),
      );
      for (const [message, fields] of entries) {
        const index = fields.indexOf("taskId");
        if (index >= 0 && ids.has(fields[index + 1])) {
          rcli(
            "XACK",
            prefix + "stream:ai:tasks",
            prefix + "ai-workers",
            message,
          );
          rcli("XDEL", prefix + "stream:ai:tasks", message);
        }
      }
    }
    sql(
      `DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id=${Number(uid)});DELETE FROM quota_ledger WHERE user_id=${Number(uid)};DELETE FROM ai_task WHERE user_id=${Number(uid)};DELETE FROM ai_quota_day WHERE user_id=${Number(uid)};DELETE FROM audit_log WHERE actor_id=${Number(uid)} OR target_user_id=${Number(uid)};DELETE FROM app_user WHERE id=${Number(uid)}`,
    );
    const sessionSet = prefix + "auth:user:sessions:" + uid,
      tokens = rcli("SMEMBERS", sessionSet).split("\n").filter(Boolean);
    rcli(
      "DEL",
      sessionSet,
      ...tokens.map((t) => prefix + "auth:session:" + t),
      prefix +
        "rate:login:email:" +
        crypto.createHash("sha256").update(email).digest("hex"),
    );
    for (const pattern of [
      `${prefix}ai:quota:${uid}:*`,
      `${prefix}ai:idem:${uid}:*`,
    ]) {
      const keys = rcli("--scan", "--pattern", pattern)
        .split("\n")
        .filter(Boolean);
      if (keys.length) rcli("DEL", ...keys);
    }
  }
}
let browser;
const errors = [];
(async () => {
  try {
    fs.mkdirSync(path.join(root, ".run"), { recursive: true });
    const log = fs.openSync(
      path.join(root, ".run/m3-browser-fixtures.log"),
      "w",
    );
    const javaHome = cp
      .execFileSync("/usr/libexec/java_home", ["-v", "17"], {
        encoding: "utf8",
      })
      .trim();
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
    const owner = await browser.newPage({
        viewport: { width: 1440, height: 1000 },
      }),
      admin = await browser.newPage({
        viewport: { width: 1440, height: 1000 },
      });
    for (const page of [owner, admin])
      page.on("pageerror", (e) => errors.push(e.message));
    async function login(page, email) {
      await page.goto(base + "/login");
      await page.getByPlaceholder("name@lab.edu").fill(email);
      await page.getByPlaceholder("请输入密码", { exact: true }).fill(password);
      await page.getByRole("button", { name: "进入工作台" }).click();
      await page.waitForURL("**/dashboard");
    }
    async function create(page, title, scenario = "SUCCESS", duration = 3) {
      await page.getByRole("button", { name: /创建模拟任务/ }).click();
      const modal = page.getByRole("dialog", { name: "创建模拟任务" });
      await modal.getByLabel("任务标题", { exact: true }).fill(title);
      await modal
        .getByLabel("任务输入", { exact: true })
        .fill("PRIVATE-M3-INPUT-" + suffix);
      await modal
        .getByLabel("演示时长（秒）", { exact: true })
        .fill(String(duration));
      if (scenario === "FAIL") {
        await modal.getByLabel("模拟场景", { exact: true }).press("ArrowDown");
        await page
          .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
          .getByText("模拟失败", { exact: true })
          .click();
      }
      return modal;
    }
    async function save(page, modal) {
      const [result] = await Promise.all([
        page.waitForResponse(
          (r) =>
            r.url().endsWith("/api/ai/tasks") &&
            r.request().method() === "POST",
        ),
        modal.getByRole("button", { name: "提交任务", exact: true }).click(),
      ]);
      assert.equal(result.status(), 202);
      await modal.waitFor({ state: "hidden" });
      return (await result.json()).task.id;
    }
    async function closeDetail(page) {
      await page.locator(".taskDetailDrawer .ant-drawer-close").click();
      await page.locator(".taskDetailDrawer").waitFor({ state: "hidden" });
    }
    await login(owner, ownerEmail);
    await owner.goto(base + "/tasks");
    await owner
      .getByRole("heading", { name: "任务中心", exact: true })
      .waitFor();
    await owner.getByText("执行服务在线", { exact: true }).waitFor();
    assert.equal(
      (await owner.request.get(base + "/api/admin/tasks")).status(),
      403,
    );
    // 首次请求真实受理后丢弃响应，再点击重试；必须使用同一 key、同一任务 ID。
    const keys = [];
    let firstId,
      intercepted = false;
    await owner.route("**/api/ai/tasks", async (route) => {
      if (route.request().method() !== "POST") return route.continue();
      keys.push(route.request().headers()["idempotency-key"]);
      if (!intercepted) {
        intercepted = true;
        const response = await route.fetch();
        assert.equal(response.status(), 202);
        firstId = (await response.json()).task.id;
        await route.abort("failed");
      } else await route.continue();
    });
    let modal = await create(owner, "网络重试后的同一任务", "SUCCESS", 3);
    await modal.getByRole("button", { name: "提交任务", exact: true }).click();
    await modal
      .getByText("网络连接失败，请确认服务已启动", { exact: true })
      .waitFor();
    await modal
      .locator(".ant-modal-footer .ant-btn-primary:not(.ant-btn-loading)")
      .waitFor();
    const [retried] = await Promise.all([
      owner.waitForResponse(
        (r) =>
          r.url().endsWith("/api/ai/tasks") && r.request().method() === "POST",
      ),
      modal.getByRole("button", { name: "重试提交", exact: true }).click(),
    ]);
    assert.equal(retried.status(), 200);
    assert.equal((await retried.json()).task.id, firstId);
    assert.equal(keys[0], keys[1]);
    await owner.unroute("**/api/ai/tasks");
    await modal.waitFor({ state: "hidden" });
    let details = owner.locator(".taskDetailDrawer");
    await details
      .getByRole("heading", { name: "模拟任务结果", exact: true })
      .waitFor();
    await details.getByText("已完成", { exact: true }).waitFor();
    await owner
      .locator(".ant-message-notice")
      .last()
      .waitFor({ state: "hidden" });
    await owner.screenshot({
      path: path.join(root, "docs/images/m3a-task-result.png"),
    });
    await closeDetail(owner);
    await owner.waitForFunction(
      () =>
        document.querySelectorAll(".taskQuotaGrid strong")[2]?.textContent ===
        "19",
    );
    modal = await create(owner, "模拟失败任务", "FAIL", 1);
    const failureId = await save(owner, modal);
    details = owner.locator(".taskDetailDrawer");
    await details.getByText("模拟任务执行失败", { exact: true }).waitFor();
    await details
      .getByRole("button", { name: "用相同内容新建", exact: true })
      .click();
    modal = owner.getByRole("dialog", { name: "创建模拟任务" });
    assert.equal(
      await modal.getByLabel("任务输入", { exact: true }).inputValue(),
      "PRIVATE-M3-INPUT-" + suffix,
    );
    await modal
      .getByLabel("任务标题", { exact: true })
      .fill("可取消的运行任务");
    await modal.getByLabel("演示时长（秒）", { exact: true }).fill("8");
    await modal.getByLabel("模拟场景", { exact: true }).press("ArrowDown");
    await owner
      .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
      .getByText("正常完成", { exact: true })
      .click();
    const cancelId = await save(owner, modal);
    assert.notEqual(cancelId, failureId);
    details = owner.locator(".taskDetailDrawer");
    await details.getByText("执行中", { exact: true }).waitFor();
    await details
      .getByRole("button", { name: "取消任务", exact: true })
      .click();
    await owner
      .getByRole("dialog", { name: "取消这项任务？" })
      .getByRole("button", { name: "确认取消", exact: true })
      .click();
    await details.getByText("任务已取消", { exact: true }).waitFor();
    await closeDetail(owner);
    await owner.reload();
    await owner
      .getByRole("button", { name: "网络重试后的同一任务", exact: true })
      .click();
    await owner
      .locator(".taskDetailDrawer")
      .getByRole("heading", { name: "模拟任务结果", exact: true })
      .waitFor();
    await closeDetail(owner);
    const filter = owner.getByRole("combobox", { name: "按任务状态筛选" });
    await filter.click();
    await owner
      .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
      .getByText("已完成", { exact: true })
      .click();
    await owner.waitForFunction(
      () =>
        document.querySelectorAll(
          ".taskListCard .ant-table-tbody tr[data-row-key]",
        ).length === 1,
    );
    await owner.locator(".taskToolbar .ant-select").hover();
    await owner.locator(".taskToolbar .ant-select-clear").click();
    await owner.waitForFunction(
      () =>
        document.querySelectorAll(
          ".taskListCard .ant-table-tbody tr[data-row-key]",
        ).length === 3,
    );
    await owner
      .locator(".ant-message-notice")
      .last()
      .waitFor({ state: "hidden" });
    await owner.screenshot({
      path: path.join(root, "docs/images/m3a-task-center.png"),
    });
    await owner.setViewportSize({ width: 390, height: 844 });
    try {
      await owner.waitForFunction(
        () => document.documentElement.scrollWidth <= innerWidth,
        undefined,
        { timeout: 4000 },
      );
    } catch (error) {
      console.error(
        await owner.evaluate(() => ({
          width: innerWidth,
          scrollWidth: document.documentElement.scrollWidth,
          overflow: [...document.querySelectorAll("body *")]
            .map((el) => ({
              tag: el.tagName,
              className: typeof el.className === "string" ? el.className : "",
              right: el.getBoundingClientRect().right,
              width: el.getBoundingClientRect().width,
            }))
            .filter((el) => el.right > innerWidth + 1)
            .slice(0, 15),
        })),
      );
      throw error;
    }
    await owner.screenshot({
      path: path.join(root, "docs/images/m3a-task-mobile.png"),
      fullPage: true,
    });
    modal = await create(owner, "运维取消演示", "SUCCESS", 10);
    const adminCancelId = await save(owner, modal);
    await login(admin, adminEmail);
    await admin.goto(base + "/admin/tasks");
    await admin
      .getByRole("heading", { name: "任务运维", exact: true })
      .waitFor();
    const row = admin
      .getByRole("row")
      .filter({ hasText: adminCancelId.slice(0, 8) });
    await row.getByRole("button", { name: /取\s*消/, exact: true }).click();
    await admin
      .getByRole("dialog", { name: "取消这项任务？" })
      .getByRole("button", { name: "确认取消", exact: true })
      .click();
    await owner
      .locator(".taskDetailDrawer")
      .getByText("任务已取消", { exact: true })
      .waitFor();
    const adminText = await admin.locator("body").innerText();
    assert.ok(!adminText.includes("PRIVATE-M3-INPUT-" + suffix));
    assert.ok(!adminText.includes("网络重试后的同一任务"));
    assert.equal(
      (await admin.request.get(base + "/api/ai/tasks/" + firstId)).status(),
      404,
    );
    await admin
      .locator(".ant-message-notice")
      .last()
      .waitFor({ state: "hidden" });
    await admin.screenshot({
      path: path.join(root, "docs/images/m3a-admin-tasks.png"),
    });
    assert.deepEqual(errors, []);
    console.log(
      "PASS: real Java/Python mock tasks; lost-response retry uses same key/id and single debit; success/failure/running cancellation/new intent; refresh result; filtering; mobile layout; admin metadata-only/cancellation; private access denied; no page errors",
    );
  } catch (error) {
    if (browser) {
      let index = 0;
      for (const context of browser.contexts())
        for (const page of context.pages())
          await page
            .screenshot({
              path: path.join(root, `.run/m3-error-${index++}.png`),
            })
            .catch(() => {});
    }
    throw error;
  } finally {
    if (browser) await browser.close();
    cleanup();
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
