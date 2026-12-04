const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs");
const path = require("path");
const cp = require("child_process");
const crypto = require("crypto");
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
if (process.env.USE_LOCAL_MAIL === "1")
  Object.assign(env, {
    MAIL_HOST: "127.0.0.1",
    MAIL_PORT: "1025",
    MAIL_USERNAME: "",
    MAIL_PASSWORD: "",
    MAIL_AUTH: "false",
    MAIL_SSL: "false",
    MAIL_STARTTLS: "false",
    MAIL_FROM: "no-reply@researchhub.local",
    REDIS_PREFIX: "researchhub:test:local-mail:",
    MAIL_BOOTSTRAP_ENABLED: "false",
  });
if (!["127.0.0.1", "localhost"].includes(env.MAIL_HOST || "127.0.0.1")) {
  throw new Error(
    "Browser regression requires local SMTP capture; do not send generated test accounts through real SMTP.",
  );
}
const run = crypto.randomUUID().replaceAll("-", "").slice(0, 8);
const adminAddress = "m1-browser-admin-" + run + "@example.org";
const userAddress = "m1-browser-user-" + run + "@example.org";
fs.mkdirSync(path.join(root, ".run"), { recursive: true });
const adminLog = fs.openSync(path.join(root, ".run/browser-admin.log"), "w");
cp.execFileSync(
  path.join(root, "scripts/backend.sh"),
  ["admin", adminAddress],
  { cwd: root, env, stdio: ["ignore", adminLog, adminLog] },
);
fs.closeSync(adminLog);
function cleanup() {
  const mysql = process.env.MYSQL_CLI || "/usr/local/mysql/bin/mysql";
  const sqlEnv = { ...env, MYSQL_PWD: env.MYSQL_PASSWORD };
  const args = [
    "-h",
    env.MYSQL_HOST || "127.0.0.1",
    "-P",
    env.MYSQL_PORT || "3306",
    "-u",
    env.MYSQL_USERNAME || "root",
    "-N",
    "researchhub",
    "-e",
  ];
  const ids = cp
    .execFileSync(
      mysql,
      [
        ...args,
        `SELECT id FROM app_user WHERE email IN ('${adminAddress}','${userAddress}')`,
      ],
      { env: sqlEnv, encoding: "utf8" },
    )
    .trim()
    .split("\n")
    .filter(Boolean);
  const redis = process.env.REDIS_CLI || "/opt/homebrew/bin/redis-cli";
  const rargs = [
    "-h",
    env.REDIS_HOST || "127.0.0.1",
    "-p",
    env.REDIS_PORT || "6379",
    "-n",
    "6",
    "--raw",
  ];
  const rEnv = { ...env, REDISCLI_AUTH: env.REDIS_PASSWORD };
  const prefix = env.REDIS_PREFIX || "researchhub:";
  for (const id of ids) {
    const set = prefix + "auth:user:sessions:" + id;
    const tokens = cp
      .execFileSync(redis, [...rargs, "SMEMBERS", set], {
        env: rEnv,
        encoding: "utf8",
      })
      .trim()
      .split("\n")
      .filter(Boolean);
    cp.execFileSync(
      redis,
      [
        ...rargs,
        "DEL",
        set,
        ...tokens.map((t) => prefix + "auth:session:" + t),
      ],
      { env: rEnv },
    );
    cp.execFileSync(
      mysql,
      [
        ...args,
        `DELETE FROM audit_log WHERE actor_id=${Number(id)} OR target_user_id=${Number(id)}; DELETE FROM app_user WHERE id=${Number(id)}`,
      ],
      { env: sqlEnv },
    );
  }
  for (const address of [adminAddress, userAddress]) {
    const hash = crypto.createHash("sha256").update(address).digest("hex");
    cp.execFileSync(
      redis,
      [
        ...rargs,
        "DEL",
        prefix + "auth:code:" + hash,
        prefix + "auth:attempts:" + hash,
        prefix + "rate:code:cooldown:" + hash,
        prefix + "rate:code:email:" + hash,
        prefix + "rate:login:email:" + hash,
      ],
      { env: rEnv },
    );
  }
  for (const file of fs.readdirSync(path.join(root, "infra/captured-mail"))) {
    const p = path.join(root, "infra/captured-mail", file);
    if (
      [adminAddress, userAddress].some((a) =>
        fs.readFileSync(p, "utf8").includes("To: " + a),
      )
    )
      fs.unlinkSync(p);
  }
}
const out = path.join(root, "docs/images");
fs.mkdirSync(out, { recursive: true });
(async () => {
  const browser = await chromium.launch({
    channel: process.env.BROWSER_CHANNEL || "chrome",
    headless: true,
  });
  try {
    let errors = [];
    const user = await browser.newPage({
      viewport: { width: 1440, height: 960 },
    });
    const admin = await browser.newPage({
      viewport: { width: 1440, height: 960 },
    });
    const mail = await browser.newPage();
    for (const p of [user, admin])
      p.on("pageerror", (e) => errors.push(e.message));
    async function login(page, address) {
      await page.goto("http://127.0.0.1:5174/login");
      await page.getByRole("tab", { name: "验证码登录" }).click();
      await page.getByPlaceholder("name@lab.edu").fill(address);
      const sent = page.waitForResponse(
        (r) =>
          r.url().endsWith("/api/auth/code") && r.request().method() === "POST",
      );
      await page
        .getByRole("button", { name: "获取验证码", exact: true })
        .click();
      const res = await sent;
      if (res.status() !== 200)
        throw Error("code " + res.status() + (await res.text()));
      await mail.goto("http://127.0.0.1:8025");
      const content = await mail
        .locator("article")
        .filter({ hasText: address })
        .first()
        .innerText();
      const code = content.match(/验证码：(\d{6})/)[1];
      await page.getByPlaceholder("6 位数字").fill(code);
      await page.getByRole("button", { name: "进入工作台" }).click();
      await page.waitForURL("**/dashboard");
    }
    const address = userAddress;
    await user.goto("http://127.0.0.1:5174/login");
    await user.getByPlaceholder("name@lab.edu").waitFor();
    await user.screenshot({ path: out + "/login.png" });
    await login(user, address);
    await user.screenshot({ path: out + "/dashboard.png" });
    await user.reload();
    await user.waitForURL("**/dashboard");
    await user.getByRole("link", { name: "个人信息", exact: true }).click();
    await user.getByText("账号状态", { exact: true }).waitFor();
    await user.screenshot({ path: out + "/profile.png" });
    await user.getByRole("button", { name: "设置密码", exact: true }).click();
    await user.getByLabel("新密码", { exact: true }).fill("browser-secret-123");
    await user
      .getByLabel("确认新密码", { exact: true })
      .fill("browser-secret-123");
    await user.getByRole("button", { name: "保存密码", exact: true }).click();
    await user.waitForURL("**/login");
    await user.getByPlaceholder("name@lab.edu").fill(address);
    await user
      .getByPlaceholder("请输入密码", { exact: true })
      .fill("browser-secret-123");
    await user.getByRole("button", { name: "进入工作台" }).click();
    await user.waitForURL("**/dashboard");

    await user.goto("http://127.0.0.1:5174/admin/users");
    await user.getByText("无管理权限", { exact: true }).waitFor();
    await login(admin, adminAddress);
    await admin.getByRole("link", { name: "用户管理", exact: true }).click();
    const row = admin.getByRole("row").filter({ hasText: address });
    await row.waitFor();
    await admin.locator(".ant-spin-spinning").waitFor({ state: "hidden" });
    await admin.waitForTimeout(3200);
    await admin.screenshot({ path: out + "/admin-users.png" });
    await row.getByRole("button", { name: /禁\s*用/ }).click();
    await admin.getByRole("button", { name: /确\s*认/ }).click();
    await row.getByText("已禁用", { exact: true }).waitFor();
    await user.reload();
    await user.waitForURL("**/login");
    await row.getByRole("button", { name: /启\s*用/ }).click();
    await admin.getByRole("button", { name: /确\s*认/ }).click();
    await row.getByText("正常", { exact: true }).waitFor();
    await admin.getByRole("button", { name: /退\s*出/ }).click();
    await admin.waitForURL("**/login");
    await user.setViewportSize({ width: 390, height: 844 });
    await user.screenshot({ path: out + "/login-mobile.png" });
    if (errors.length) throw Error(errors.join("\n"));
    console.log(
      "PASS: browser SMTP code login, password setup and password login, refresh recovery, profile, USER 403 UI, admin list, disable/enable, forced logout, logout, mobile login; no page errors",
    );
  } finally {
    await browser.close();
    cleanup();
  }
})().catch((e) => {
  console.error(e);
  process.exit(1);
});
