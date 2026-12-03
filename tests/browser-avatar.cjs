// 头像真实前后端验收；生成临时账号与合成图片，不发送邮件。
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
const email = `avatar-${crypto.randomUUID().slice(0, 8)}@example.org`,
  password = "temporary-avatar-secret",
  base = "http://127.0.0.1:5174",
  prefix = env.REDIS_PREFIX || "researchhub:";
const avatarRoot = path.resolve(
  root,
  "backend",
  env.AVATAR_STORAGE_ROOT || "../.data/avatars",
);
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
const stored = new Set(),
  errors = [];
let browser;
async function imageLoaded(locator) {
  await locator.waitFor();
  await locator.evaluate((img) => img.decode());
  assert.ok(
    await locator.evaluate(
      (img) => img.naturalWidth === 512 && img.naturalHeight === 512,
    ),
  );
}
async function upload(page, payload) {
  await page.getByRole("button", { name: "更换头像", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "更换头像" });
  await page.waitForFunction(() => {
    const element = document.querySelector('[role="dialog"]');
    return (
      element &&
      getComputedStyle(element).opacity === "1" &&
      !/ant-zoom-(appear|enter|leave)/.test(element.className)
    );
  });
  await dialog.getByLabel("选择头像图片").setInputFiles(payload);
  await dialog.getByRole("group", { name: "头像裁剪区域" }).waitFor();
  await dialog.locator(".avatarCropImage").evaluate((img) => img.decode());
  await page.waitForFunction(
    () => document.querySelector(".avatarCropPreview canvas")?.width === 512,
  );
  await page.evaluate(async () => {
    await Promise.all(
      document
        .getAnimations()
        .filter((a) => a.effect?.getComputedTiming().iterations !== Infinity)
        .map((a) => a.finished.catch(() => {})),
    );
  });
  return dialog;
}
async function save(page, dialog) {
  const response = page.waitForResponse(
    (r) =>
      r.url().endsWith("/api/me/avatar") && r.request().method() === "POST",
  );
  await dialog.getByRole("button", { name: "保存头像" }).click();
  const result = await response;
  assert.equal(result.status(), 200);
  const user = await result.json();
  stored.add(user.avatar);
  await dialog.waitFor({ state: "hidden" });
  await imageLoaded(page.locator(".profileAvatarButton img"));
  await imageLoaded(page.locator("header img"));
  assert.equal(
    await page.locator(".profileAvatarButton img").getAttribute("src"),
    user.avatar,
  );
  assert.equal(
    await page.locator("header img").getAttribute("src"),
    user.avatar,
  );
  return user.avatar;
}
(async () => {
  try {
    fs.mkdirSync(path.join(root, ".run"), { recursive: true });
    const log = fs.openSync(path.join(root, ".run/avatar-fixture.log"), "w");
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
          env: {
            ...env,
            AVATAR_STORAGE_ROOT: avatarRoot,
            ADMIN_INIT_PASSWORD: password,
          },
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
        viewport: { width: 1440, height: 1000 },
        hasTouch: true,
      }),
      page = await context.newPage();
    page.on("pageerror", (e) => errors.push(String(e)));
    await page.goto(base + "/login");
    await page.getByPlaceholder("name@lab.edu").fill(email);
    await page.getByPlaceholder("请输入密码", { exact: true }).fill(password);
    await page.getByRole("button", { name: "进入工作台" }).click();
    await page.waitForURL("**/dashboard");
    const session = (await context.cookies()).find(
      (c) => c.name === "rh_session",
    ).value;
    await page.goto(base + "/profile");
    await page.getByRole("button", { name: "更换头像", exact: true }).waitFor();
    assert.equal(await page.locator(".profileAvatarButton img").count(), 0);
    const images = await page.evaluate(() => {
      const canvas = document.createElement("canvas");
      canvas.width = 800;
      canvas.height = 600;
      const c = canvas.getContext("2d");
      c.fillStyle = "#eaf1fb";
      c.fillRect(0, 0, 800, 600);
      c.fillStyle = "#315fa8";
      c.beginPath();
      c.arc(400, 300, 230, 0, Math.PI * 2);
      c.fill();
      c.fillStyle = "white";
      c.font = "bold 170px Georgia";
      c.textAlign = "center";
      c.fillText("RH", 400, 355);
      const jpeg = canvas.toDataURL("image/jpeg").split(",")[1];
      c.fillStyle = "#bd714b";
      c.fillRect(0, 0, 800, 600);
      c.fillStyle = "white";
      c.fillText("R", 400, 355);
      return { jpeg, png: canvas.toDataURL("image/png").split(",")[1] };
    });
    const jpg = {
      name: "research.jpg",
      mimeType: "image/jpeg",
      buffer: Buffer.from(images.jpeg, "base64"),
    };
    const png = {
      name: "research.png",
      mimeType: "image/png",
      buffer: Buffer.from(images.png, "base64"),
    };
    // 取消预览不写入数据库或文件，重新选择同一图片仍可上传。
    let dialog = await upload(page, jpg);
    await dialog.getByRole("button", { name: /取\s*消/ }).click();
    assert.equal(await page.locator(".profileAvatarButton img").count(), 0);
    dialog = await upload(page, jpg);
    await page.screenshot({
      path: path.join(root, "docs/images/avatar-preview.png"),
      fullPage: true,
    });
    const first = await save(page, dialog);
    const firstKey = first.slice("/api/avatars/".length);
    assert.ok(fs.existsSync(path.join(avatarRoot, firstKey)));
    assert.equal(
      (await context.cookies()).find((c) => c.name === "rh_session").value,
      session,
    );
    await page.reload();
    await imageLoaded(page.locator(".profileAvatarButton img"));
    await page
      .getByText("头像已更新", { exact: true })
      .first()
      .waitFor({ state: "hidden" });
    await page.screenshot({
      path: path.join(root, "docs/images/profile-avatar.png"),
      animations: "disabled",
      fullPage: true,
    });
    await page.goto(base + "/admin/users");
    const row = page.getByRole("row").filter({ hasText: email });
    await imageLoaded(row.locator("img"));
    assert.equal(await row.locator("img").getAttribute("src"), first);
    await page.goto(base + "/profile");
    // 非法选择保留现有头像，并禁用保存。
    await page.getByRole("button", { name: "更换头像", exact: true }).click();
    dialog = page.getByRole("dialog", { name: "更换头像" });
    await dialog.getByLabel("选择头像图片").setInputFiles({
      name: "fake.png",
      mimeType: "image/png",
      buffer: Buffer.from("broken image"),
    });
    await dialog
      .getByText("图片无法读取，请重新选择", { exact: true })
      .waitFor();
    assert.ok(
      await dialog.getByRole("button", { name: "保存头像" }).isDisabled(),
    );
    await dialog.getByLabel("选择头像图片").setInputFiles({
      name: "large.png",
      mimeType: "image/png",
      buffer: Buffer.alloc(5 * 1024 * 1024 + 1),
    });
    await dialog
      .getByText("请选择不超过 5 MB 的 JPG 或 PNG 图片", { exact: true })
      .waitFor();
    await dialog.getByRole("button", { name: /取\s*消/ }).click();
    assert.equal(
      await page.locator(".profileAvatarButton img").getAttribute("src"),
      first,
    );
    dialog = await upload(page, png);
    const second = await save(page, dialog);
    assert.notEqual(first, second);
    assert.equal(fs.existsSync(path.join(avatarRoot, firstKey)), false);
    assert.equal((await context.request.get(base + first)).status(), 404);
    // 6000×5000 原图超过旧宽高/总像素限制，仍可进入裁剪；三个色带用于验证真实选区。
    const largeImage = await page.evaluate(() => {
      const canvas = document.createElement("canvas");
      canvas.width = 6000;
      canvas.height = 5000;
      const c = canvas.getContext("2d");
      for (const [i, color] of ["#e45353", "#3c996b", "#315fa8"].entries()) {
        c.fillStyle = color;
        c.fillRect(i * 2000, 0, 2000, 5000);
      }
      return canvas.toDataURL("image/png").split(",")[1];
    });
    const large = {
      name: "large-source.png",
      mimeType: "image/png",
      buffer: Buffer.from(largeImage, "base64"),
    };
    assert.ok(large.buffer.length < 5 * 1024 * 1024);
    dialog = await upload(page, large);
    const region = dialog.getByRole("group", { name: "头像裁剪区域" }),
      range = dialog.getByRole("slider", { name: "缩放图片" });
    const pixel = () =>
      dialog
        .locator(".avatarCropPreview canvas")
        .evaluate((canvas) =>
          Array.from(canvas.getContext("2d").getImageData(256, 256, 1, 1).data),
        );
    let color = await pixel();
    assert.ok(color[1] > color[0]);
    await range.focus();
    await range.press("End");
    assert.equal(Number(await range.inputValue()), 8);
    await range.press("Home");
    assert.equal(Number(await range.inputValue()), 1);
    let box = await region.boundingBox();
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.mouse.wheel(0, -120);
    await page.waitForFunction(
      () =>
        Number(document.querySelector('input[aria-label="缩放图片"]').value) >
        1,
    );
    await dialog.getByRole("button", { name: /重\s*置/ }).click();
    assert.equal(Number(await range.inputValue()), 1);
    // 放大后把原图拖向右，选择左侧红色区域，预览应从绿色变成红色。
    for (let i = 0; i < 4; i++)
      await dialog
        .getByRole("button", { name: "放大图片", exact: true })
        .click();
    box = await region.boundingBox();
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.mouse.down();
    await page.mouse.move(box.x + box.width / 2 + 200, box.y + box.height / 2, {
      steps: 12,
    });
    await page.mouse.up();
    color = await pixel();
    assert.ok(color[0] > 210 && color[1] < 110 && color[2] < 110);
    // 键盘也可微调位置，并可复位。
    const before = await dialog
      .locator(".avatarCropImage")
      .evaluate((img) => img.style.left);
    await region.focus();
    await region.press("ArrowRight");
    assert.notEqual(
      await dialog
        .locator(".avatarCropImage")
        .evaluate((img) => img.style.left),
      before,
    );
    await page.screenshot({
      path: path.join(root, "docs/images/avatar-crop.png"),
      fullPage: true,
    });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.ok(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    );
    // 手机单指拖动同一选区，选择右侧绿色；只保存最终裁剪结果。
    await region.scrollIntoViewIfNeeded();
    box = await region.boundingBox();
    const touch = await context.newCDPSession(page),
      x = box.x + box.width / 2,
      y = box.y + box.height / 2;
    await touch.send("Input.dispatchTouchEvent", {
      type: "touchStart",
      touchPoints: [{ x, y, id: 1 }],
    });
    for (let i = 1; i <= 10; i++)
      await touch.send("Input.dispatchTouchEvent", {
        type: "touchMove",
        touchPoints: [{ x: x - i * 10, y, id: 1 }],
      });
    await touch.send("Input.dispatchTouchEvent", {
      type: "touchEnd",
      touchPoints: [],
    });
    color = await pixel();
    assert.ok(color[1] > color[0]);
    await page.screenshot({
      path: path.join(root, "docs/images/avatar-crop-mobile.png"),
      fullPage: true,
    });
    const finalAvatar = await save(page, dialog);
    const savedColor = await page
      .locator(".profileAvatarButton img")
      .evaluate((img) => {
        const c = document.createElement("canvas");
        c.width = 512;
        c.height = 512;
        const context = c.getContext("2d");
        context.drawImage(img, 0, 0);
        return Array.from(context.getImageData(256, 256, 1, 1).data);
      });
    assert.deepEqual(savedColor, color);
    assert.equal((await context.request.get(base + second)).status(), 404);
    await page
      .getByText("头像已更新", { exact: true })
      .first()
      .waitFor({ state: "hidden" });
    await page.screenshot({
      path: path.join(root, "docs/images/profile-avatar-mobile.png"),
      fullPage: true,
    });
    await page.getByRole("button", { name: "更换头像", exact: true }).click();
    dialog = page.getByRole("dialog", { name: "更换头像" });
    const removed = page.waitForResponse(
      (r) =>
        r.url().endsWith("/api/me/avatar") && r.request().method() === "DELETE",
    );
    await dialog.getByRole("button", { name: "恢复默认" }).click();
    assert.equal((await removed).status(), 200);
    await dialog.waitFor({ state: "hidden" });
    assert.equal(await page.locator(".profileAvatarButton img").count(), 0);
    assert.equal(await page.locator("header img").count(), 0);
    await page.reload();
    await page.getByRole("button", { name: "更换头像", exact: true }).waitFor();
    assert.equal(await page.locator(".profileAvatarButton img").count(), 0);
    assert.equal((await context.request.get(base + finalAvatar)).status(), 404);
    assert.equal(
      fs.existsSync(
        path.join(avatarRoot, finalAvatar.slice("/api/avatars/".length)),
      ),
      false,
    );
    const anonymous = await browser.newContext();
    assert.equal((await anonymous.request.get(base + second)).status(), 401);
    assert.deepEqual(errors, []);
    console.log(
      "PASS: JPG/PNG preview/cancel/upload/replace/remove; 6000x5000 original; mouse/touch pan; slider/wheel/button zoom and reset; keyboard adjustment; saved pixels match selected preview; current header/profile/admin avatar; refresh persistence; old files removed; authenticated image access; original session retained; mobile layout; no page errors",
    );
  } finally {
    if (browser) await browser.close();
    const id = sql(`SELECT id FROM app_user WHERE email='${email}'`);
    if (id) {
      const current = sql(
        `SELECT COALESCE(avatar,'') FROM app_user WHERE id=${Number(id)}`,
      );
      if (current) stored.add(current);
      const set = prefix + "auth:user:sessions:" + id,
        tokens = redis("SMEMBERS", set).split("\n").filter(Boolean);
      redis("DEL", set, ...tokens.map((t) => prefix + "auth:session:" + t));
      sql(
        `DELETE FROM audit_log WHERE actor_id=${Number(id)} OR target_user_id=${Number(id)};DELETE FROM app_user WHERE id=${Number(id)}`,
      );
    }
    for (const url of stored) {
      assert.match(url, /^\/api\/avatars\/[a-f0-9-]{36}\.png$/);
      fs.rmSync(path.join(avatarRoot, url.slice("/api/avatars/".length)), {
        force: true,
      });
    }
    redis(
      "DEL",
      prefix +
        "rate:login:email:" +
        crypto.createHash("sha256").update(email).digest("hex"),
    );
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
