// 昵称真实联调验收：只创建临时账号，使用密码登录，不发送邮件。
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
const email = `profile-${crypto.randomUUID().slice(0, 8)}@example.org`,
  password = "temporary-profile-secret",
  nickname = "科研同学";
const prefix = env.REDIS_PREFIX || "researchhub:",
  base = "http://127.0.0.1:5174";
function sql(statement) {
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
        statement,
      ],
      { env: { ...env, MYSQL_PWD: env.MYSQL_PASSWORD }, encoding: "utf8" },
    )
    .trim();
}
function redis(...args) {
  return cp
    .execFileSync(
      process.env.REDIS_CLI || "/opt/homebrew/bin/redis-cli",
      ["-h", env.REDIS_HOST, "-p", env.REDIS_PORT, "-n", "6", "--raw", ...args],
      { env: { ...env, REDISCLI_AUTH: env.REDIS_PASSWORD }, encoding: "utf8" },
    )
    .trim();
}
let browser;
const errors = [];
async function login(page) {
  page.on("pageerror", (e) => errors.push(String(e)));
  await page.goto(base + "/login");
  await page.getByPlaceholder("name@lab.edu").fill(email);
  await page.getByPlaceholder("请输入密码", { exact: true }).fill(password);
  await page.getByRole("button", { name: "进入工作台" }).click();
  await page.waitForURL("**/dashboard");
}
async function header(page, name) {
  await page.locator("header").getByText(name, { exact: true }).waitFor();
}
async function update(page, value, expected) {
  await page.getByRole("button", { name: "修改昵称", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "修改昵称" });
  await dialog.getByLabel("昵称", { exact: true }).fill(value);
  const response = page.waitForResponse(
    (r) => r.url().endsWith("/api/me") && r.request().method() === "PATCH",
  );
  await dialog.getByRole("button", { name: "保存昵称" }).click();
  const result = await response;
  assert.equal(result.status(), 200);
  assert.equal((await result.json()).nickname, expected);
  await dialog.waitFor({ state: "hidden" });
  await header(page, expected || email);
  await page
    .getByRole("heading", { name: expected || email, exact: true })
    .waitFor();
}
(async () => {
  try {
    fs.mkdirSync(path.join(root, ".run"), { recursive: true });
    const log = fs.openSync(path.join(root, ".run/profile-fixture.log"), "w");
    const javaHome = fs.existsSync("/usr/libexec/java_home")
      ? cp
          .execFileSync("/usr/libexec/java_home", ["-v", "17"], {
            encoding: "utf8",
          })
          .trim()
      : env.JAVA_HOME;
    try {
      cp.execFileSync(
        path.join(javaHome, "bin/java"),
        [
          "-jar",
          path.join(root, "backend/target/researchhub-backend-0.1.0.jar"),
          "--spring.main.web-application-type=none",
          "--init-admin=" + email,
        ],
        {
          cwd: root,
          env: { ...env, ADMIN_INIT_PASSWORD: password },
          stdio: ["ignore", log, log],
          timeout: 45000,
        },
      );
    } finally {
      fs.closeSync(log);
    }
    browser = await chromium.launch({
      channel: process.env.BROWSER_CHANNEL || "chrome",
      headless: true,
    });
    const context = await browser.newContext({
      viewport: { width: 1440, height: 960 },
    });
    const page = await context.newPage();
    await login(page);
    await header(page, email);
    await page
      .getByRole("heading", { name: "你好，" + email, exact: true })
      .waitFor();
    const originalSession = (await context.cookies()).find(
      (c) => c.name === "rh_session",
    ).value;
    // 第二个设备保留原登录态；改名不会让任何设备退出登录。
    const second = await browser.newContext();
    const secondPage = await second.newPage();
    await login(secondPage);
    await page.goto(base + "/profile");
    await page.getByRole("button", { name: "修改昵称", exact: true }).waitFor();
    assert.equal(await page.getByText("用户 ID", { exact: true }).count(), 0);
    await page
      .locator(".nicknameRow")
      .getByText("未设置", { exact: true })
      .waitFor();
    await update(page, "  " + nickname + "  ", nickname);
    assert.equal(
      (await context.cookies()).find((c) => c.name === "rh_session").value,
      originalSession,
    );
    await secondPage.reload();
    await secondPage
      .getByRole("heading", { name: "你好，" + nickname, exact: true })
      .waitFor();
    await page.reload();
    await page.getByRole("heading", { name: nickname, exact: true }).waitFor();
    await page.getByText("昵称已更新", { exact: true }).waitFor({ state: "hidden" });
    await page.screenshot({
      path: path.join(root, "docs/images/profile-nickname.png"),
      fullPage: true,
    });
    await page.goto(base + "/dashboard");
    await page
      .getByRole("heading", { name: "你好，" + nickname, exact: true })
      .waitFor();
    await page.goto(base + "/admin/users");
    const row = page.getByRole("row").filter({ hasText: email });
    await row.getByText(nickname, { exact: true }).waitFor();
    await row.getByText(email, { exact: true }).waitFor();
    await page.goto(base + "/profile");
    // 取消编辑不持久化；再次打开显示已保存值。
    await page.getByRole("button", { name: "修改昵称", exact: true }).click();
    let dialog = page.getByRole("dialog", { name: "修改昵称" });
    await dialog.getByLabel("昵称", { exact: true }).fill("未保存的名字");
    await dialog.getByRole("button", { name: /取\s*消/ }).click();
    await page.getByRole("button", { name: "修改昵称", exact: true }).click();
    dialog = page.getByRole("dialog", { name: "修改昵称" });
    assert.equal(
      await dialog.getByLabel("昵称", { exact: true }).inputValue(),
      nickname,
    );
    await dialog.getByRole("button", { name: /取\s*消/ }).click();
    // 长昵称在手机布局中仍可编辑，不把页面撑出屏幕。
    await page.setViewportSize({ width: 390, height: 844 });
    await update(page, "研".repeat(40), "研".repeat(40));
    assert.ok(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    );
    await page.getByText("昵称已更新", { exact: true }).waitFor({ state: "hidden" });
    await page.screenshot({
      path: path.join(root, "docs/images/profile-nickname-mobile.png"),
      fullPage: true,
    });
    await update(page, "", "");
    await page
      .locator(".nicknameRow")
      .getByText("未设置", { exact: true })
      .waitFor();
    await page.reload();
    await header(page, email);
    await page.getByRole("heading", { name: email, exact: true }).waitFor();
    assert.ok(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    );
    await page.setViewportSize({ width: 1440, height: 960 });
    await page.goto(base + "/admin/users");
    const fallbackRow = page.getByRole("row").filter({ hasText: email });
    await fallbackRow.getByText(email, { exact: true }).waitFor();
    assert.equal(
      await fallbackRow.getByText(email, { exact: true }).count(),
      1,
    );
    await secondPage.reload();
    await secondPage
      .getByRole("heading", { name: "你好，" + email, exact: true })
      .waitFor();
    assert.deepEqual(errors, []);
    console.log(
      "PASS: email fallback; hidden user ID; nickname edit/trim/cancel/clear; immediate header/dashboard/profile/admin display; persistence; second device remains signed in; mobile long nickname layout; no page errors",
    );
  } finally {
    if (browser) await browser.close();
    const id = sql(`SELECT id FROM app_user WHERE email='${email}'`);
    if (id) {
      const set = prefix + "auth:user:sessions:" + id;
      const tokens = redis("SMEMBERS", set).split("\n").filter(Boolean);
      redis("DEL", set, ...tokens.map((t) => prefix + "auth:session:" + t));
      sql(
        `DELETE FROM audit_log WHERE actor_id=${Number(id)} OR target_user_id=${Number(id)}; DELETE FROM app_user WHERE id=${Number(id)}`,
      );
    }
    redis(
      "DEL",
      prefix +
        "rate:login:email:" +
        crypto.createHash("sha256").update(email).digest("hex"),
    );
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
