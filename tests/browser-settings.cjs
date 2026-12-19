const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  base = "http://127.0.0.1:5174",
  backend = process.env.SETTINGS_TEST_BACKEND,
  temp = process.env.SETTINGS_TEST_TEMP,
  suffix = process.env.SETTINGS_TEST_SUFFIX;
if (!backend || !temp) throw new Error("Run through tests/settings_acceptance.py");
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
async function until(check) {
  for (let i = 0; i < 100; i++) {
    const result = await check();
    if (result) return result;
    await sleep(200);
  }
  throw new Error("Timed out waiting for fixture");
}
async function captures() {
  return JSON.parse(fs.readFileSync(path.join(temp, "capture.json"), "utf8"));
}
(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true });
  const errors = [];
  try {
    async function page() {
      const p = await browser.newPage({ viewport: { width: 1450, height: 1100 } });
      p.on("pageerror", (e) => errors.push(e.message));
      await p.route("**/api/**", async (route) => {
        const url = new URL(route.request().url());
        if (url.origin !== base) return route.continue();
        const response = await route.fetch({ url: backend + url.pathname + url.search });
        await route.fulfill({ response });
      });
      return p;
    }
    async function login(p, email) {
      await p.goto(base + "/login");
      await p.getByPlaceholder("name@lab.edu").fill(email);
      await p
        .getByPlaceholder("请输入密码", { exact: true })
        .fill(process.env.SETTINGS_TEST_PASSWORD);
      await p.getByRole("button", { name: "进入工作台" }).click();
      await p.waitForURL("**/dashboard");
    }
    async function write(p, url, method, body) {
      const cookie = (await p.context().cookies()).find((c) => c.name === "rh_csrf");
      return p.request.fetch(backend + url, {
        method,
        headers: { Origin: base, "X-CSRF-Token": cookie.value },
        data: body,
      });
    }
    const admin = await page();
    await login(admin, process.env.SETTINGS_TEST_ADMIN);
    await admin.goto(base + "/admin/models");
    await admin.waitForURL("**/admin/settings?tab=models");
    await admin.getByRole("heading", { name: "系统配置", exact: true }).waitFor();
    await admin.getByRole("heading", { name: "模型 API 配置", exact: true }).waitFor();
    await admin.getByRole("tab", { name: "邮件发送" }).click();
    await admin.getByRole("heading", { name: "验证码邮件", exact: true }).waitFor();
    await admin.getByRole("button", { name: "添加邮箱配置" }).click();
    let dialog = admin.getByRole("dialog", { name: "添加邮箱配置" });
    await dialog.getByText("QQ / Foxmail", { exact: true }).click();
    await admin
      .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
      .getByText("网易 163", { exact: true })
      .click();
    await dialog.getByLabel("配置名称", { exact: true }).fill("网易验证码配置");
    await dialog.getByLabel("发件邮箱", { exact: true }).fill("fixture@163.com");
    await dialog.getByLabel("授权码", { exact: true }).fill("fixture-netease-never-return");
    await dialog.getByText(/smtp.163.com/).waitFor();
    await dialog.getByRole("button", { name: "保存配置", exact: true }).click();
    await dialog.waitFor({ state: "hidden" });
    const row = (name) => admin.getByRole("row").filter({ hasText: name });
    await row("网易验证码配置").getByRole("button", { name: "编辑", exact: true }).click();
    dialog = admin.getByRole("dialog", { name: "编辑邮箱配置" });
    assert.equal(await dialog.getByLabel("授权码", { exact: true }).inputValue(), "");
    await dialog.getByLabel("配置名称", { exact: true }).fill("网易验证码配置（已编辑）");
    await dialog.getByRole("button", { name: "保存配置", exact: true }).click();
    await dialog.waitFor({ state: "hidden" });
    const response = await admin.request.get(backend + "/api/admin/mail-profiles");
    const listing = await response.text();
    assert.ok(!listing.includes("fixture-netease-never-return"));
    assert.ok(!listing.includes("secret_cipher"));
    assert.ok(!listing.includes("authorizationCode"));
    const profiles = {};
    for (const [name, email, code] of [
      ["本地发件邮箱 A", "sender-a@example.org", "fixture-good-a"],
      ["本地发件邮箱 B", "sender-b@example.org", "fixture-good-b"],
      ["错误授权配置", "sender-bad@example.org", "fixture-invalid"],
    ]) {
      const r = await write(admin, "/api/admin/mail-profiles", "POST", {
        name,
        provider: "CUSTOM",
        email,
        host: "127.0.0.1",
        port: Number(process.env.SETTINGS_TEST_SMTP_PORT),
        security: "PLAIN",
        authorizationCode: code,
      });
      assert.equal(r.status(), 200);
      profiles[name] = (await r.json()).id;
    }
    await admin.reload();
    await row("本地发件邮箱 A").getByRole("button", { name: "测试连接", exact: true }).click();
    await admin
      .locator(".ant-modal-confirm-title")
      .filter({ hasText: "邮箱连接测试成功" })
      .waitFor();
    await admin.locator(".ant-modal-confirm .ant-btn-primary").click();
    assert.equal((await captures()).length, 0);
    await row("本地发件邮箱 A").getByRole("button", { name: "启用此邮箱" }).click();
    await row("本地发件邮箱 A").getByText("已启用", { exact: true }).waitFor();
    assert.equal((await captures()).length, 0);
    const registration = await page();
    await registration.goto(base + "/login");
    await registration.getByRole("tab", { name: "验证码登录" }).click();
    const newEmail = "settings-new-" + suffix + "@example.org";
    await registration.getByPlaceholder("name@lab.edu").fill(newEmail);
    await registration.getByRole("button", { name: "获取验证码", exact: true }).click();
    const first = await until(async () => {
      const messages = await captures();
      return messages.find((m) => m.to === newEmail);
    });
    assert.equal(first.from, "sender-a@example.org");
    assert.equal(first.username, "sender-a@example.org");
    const code = first.text.match(/\d{6}/)[0];
    await registration.getByPlaceholder("6 位数字").fill(code);
    await registration.getByRole("button", { name: "进入工作台", exact: true }).click();
    await registration.waitForURL("**/dashboard");
    await row("本地发件邮箱 B").getByRole("button", { name: "启用此邮箱" }).click();
    await row("本地发件邮箱 B").getByText("已启用", { exact: true }).waitFor();
    let r = await write(admin, "/api/auth/code", "POST", {
      email: "settings-check-b-" + suffix + "@example.org",
    });
    assert.equal(r.status(), 200);
    assert.equal((await captures()).at(-1).from, "sender-b@example.org");
    await row("错误授权配置").getByRole("button", { name: "启用此邮箱" }).click();
    await admin.getByText(/SMTP 连接或认证未通过/).waitFor();
    await row("本地发件邮箱 B").getByText("已启用", { exact: true }).waitFor();
    fs.writeFileSync(path.join(temp, "restart.request"), "restart");
    await until(() => fs.existsSync(path.join(temp, "restart.done")));
    await admin.reload();
    await row("本地发件邮箱 B").getByText("已启用", { exact: true }).waitFor();
    r = await write(admin, "/api/auth/code", "POST", {
      email: "settings-restart-" + suffix + "@example.org",
    });
    assert.equal(r.status(), 200);
    assert.equal((await captures()).at(-1).from, "sender-b@example.org");
    await admin.screenshot({
      path: path.join(root, "docs/images/settings-mail-desktop.png"),
      fullPage: true,
    });
    await admin.setViewportSize({ width: 390, height: 844 });
    await admin.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await admin.screenshot({
      path: path.join(root, "docs/images/settings-mail-mobile.png"),
      fullPage: true,
    });
    await admin.setViewportSize({ width: 1450, height: 1100 });
    await row("本地发件邮箱 B").getByRole("button", { name: "停用", exact: true }).click();
    await admin.getByRole("button", { name: "停用发送", exact: true }).click();
    await admin.locator(".mailCurrent").getByText("未启用", { exact: true }).waitFor();
    const before = (await captures()).length;
    r = await write(admin, "/api/auth/code", "POST", {
      email: "settings-disabled-" + suffix + "@example.org",
    });
    assert.equal(r.status(), 503);
    assert.equal((await captures()).length, before);
    const member = await page();
    await login(member, process.env.SETTINGS_TEST_MEMBER);
    assert.equal((await member.request.get(backend + "/api/admin/mail-profiles")).status(), 403);
    await member.goto(base + "/admin/settings");
    await member.getByText("无管理权限", { exact: true }).waitFor();
    await admin.getByRole("tab", { name: "模型 API" }).click();
    await admin.getByRole("button", { name: "添加模型配置" }).waitFor();
    assert.deepEqual(errors, []);
    console.log(
      "PASS: Chrome 系统配置、网易表单、授权码留空保留、SMTP 切换与实际注册、认证失败保护、重启持久化、停用和390px布局",
    );
  } catch (error) {
    for (const [i, context] of browser.contexts().entries())
      for (const [j, p] of context.pages().entries())
        await p
          .screenshot({
            path: path.join(root, ".run", `settings-failure-${i}-${j}.png`),
            fullPage: true,
          })
          .catch(() => {});
    throw error;
  } finally {
    await browser.close();
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
