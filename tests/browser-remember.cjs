// 真实 Chrome 关闭/重开验收；临时管理员仅用于密码登录，不发送邮件。
const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  os = require("os"),
  cp = require("child_process"),
  crypto = require("crypto"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, "..");
const env = { ...process.env };
for (const line of fs
  .readFileSync(path.join(root, ".env"), "utf8")
  .split("\n")) {
  if (line && !line.startsWith("#")) {
    const i = line.indexOf("=");
    env[line.slice(0, i)] = line.slice(i + 1).replace(/^['"]|['"]$/g, "");
  }
}
const email = "remember-" + crypto.randomUUID().slice(0, 8) + "@example.org";
const password = "temporary-browser-secret";
fs.mkdirSync(path.join(root, ".run"), { recursive: true });
const log = fs.openSync(path.join(root, ".run/remember-admin.log"), "w");
cp.execFileSync(path.join(root, "scripts/backend.sh"), ["admin", email], {
  cwd: root,
  env: { ...env, ADMIN_INIT_PASSWORD: password },
  stdio: ["ignore", log, log],
});
fs.closeSync(log);
const mysql = process.env.MYSQL_CLI || "/usr/local/mysql/bin/mysql";
function sql(statement) {
  return cp
    .execFileSync(
      mysql,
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
const redis = process.env.REDIS_CLI || "/opt/homebrew/bin/redis-cli";
function rcli(...args) {
  return cp
    .execFileSync(
      redis,
      ["-h", env.REDIS_HOST, "-p", env.REDIS_PORT, "-n", "6", "--raw", ...args],
      { env: { ...env, REDISCLI_AUTH: env.REDIS_PASSWORD }, encoding: "utf8" },
    )
    .trim();
}
const prefix = env.REDIS_PREFIX || "researchhub:";
const profile = fs.mkdtempSync(path.join(os.tmpdir(), "researchhub-remember-"));
let context;
async function launch() {
  return chromium.launchPersistentContext(profile, {
    channel: process.env.BROWSER_CHANNEL || "chrome",
    headless: true,
    viewport: { width: 1440, height: 960 },
  });
}
const base = "http://127.0.0.1:5174";
async function login(page, remember) {
  await page.goto(base + "/login");
  const check = page.getByRole("checkbox", { name: "保持登录 7 天" });
  assert.equal(await check.isChecked(), true);
  await page.getByRole("tab", { name: "验证码登录" }).click();
  assert.equal(await check.isChecked(), true);
  await page.getByRole("tab", { name: "密码登录" }).click();
  if (!remember) await check.uncheck();
  await page.getByPlaceholder("name@lab.edu").fill(email);
  await page.getByPlaceholder("请输入密码", { exact: true }).fill(password);
  const response = page.waitForResponse(
    (r) =>
      r.url().endsWith("/api/auth/login") && r.request().method() === "POST",
  );
  await page.getByRole("button", { name: "进入工作台" }).click();
  const result = await response;
  assert.equal(result.status(), 200);
  assert.equal(result.request().postDataJSON().rememberMe, remember);
  await page.waitForURL("**/dashboard");
}
(async () => {
  try {
    context = await launch();
    let page = await context.newPage();
    await page.goto(base + "/login");
    await page.getByRole("checkbox", { name: "保持登录 7 天" }).waitFor();
    await page.screenshot({
      path: path.join(root, "docs/images/login-remember.png"),
    });
    await login(page, true);
    let cookies = await context.cookies(base);
    const session = cookies.find((c) => c.name === "rh_session");
    assert.ok(session.httpOnly);
    assert.ok(session.expires - Date.now() / 1000 > 604700);
    const key =
      prefix +
      "auth:session:" +
      crypto.createHash("sha256").update(session.value).digest("hex");
    assert.ok(Number(rcli("TTL", key)) > 604700);
    assert.equal(
      await page.evaluate(() =>
        localStorage.getItem("researchhub:remembered-email"),
      ),
      email,
    );
    assert.ok(
      !(await page.evaluate(() => JSON.stringify(localStorage))).includes(
        password,
      ),
    );
    await context.close();
    context = null;
    context = await launch();
    page = await context.newPage();
    await page.goto(base);
    await page.waitForURL("**/dashboard");
    assert.ok(Number(rcli("TTL", key)) > 604700);
    await page.getByRole("button", { name: /退\s*出/ }).click();
    await page.waitForURL("**/login");
    assert.equal(rcli("EXISTS", key), "0");
    assert.equal(
      await page.getByPlaceholder("name@lab.edu").inputValue(),
      email,
    );
    await login(page, false);
    cookies = await context.cookies(base);
    const short = cookies.find((c) => c.name === "rh_session");
    assert.ok(short.expires - Date.now() / 1000 <= 1800);
    assert.ok(short.expires - Date.now() / 1000 > 1750);
    assert.equal(
      await page.evaluate(() =>
        localStorage.getItem("researchhub:remembered-email"),
      ),
      null,
    );
    await page.getByRole("button", { name: /退\s*出/ }).click();
    await page.waitForURL("**/login");
    console.log(
      "PASS: checkbox defaults in both modes; rememberMe request; 7-day Cookie/Redis; real Chrome close/reopen restores login; logout revokes; unchecked 30-minute Cookie; email-only storage",
    );
  } finally {
    if (context) await context.close();
    const id = sql(`SELECT id FROM app_user WHERE email='${email}'`);
    if (id) {
      const set = prefix + "auth:user:sessions:" + id;
      const tokens = rcli("SMEMBERS", set).split("\n").filter(Boolean);
      rcli("DEL", set, ...tokens.map((t) => prefix + "auth:session:" + t));
      sql(
        `DELETE FROM audit_log WHERE actor_id=${Number(id)} OR target_user_id=${Number(id)}; DELETE FROM app_user WHERE id=${Number(id)}`,
      );
    }
    rcli(
      "DEL",
      prefix +
        "rate:login:email:" +
        crypto.createHash("sha256").update(email).digest("hex"),
    );
    fs.rmSync(profile, { recursive: true, force: true });
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
