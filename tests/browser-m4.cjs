// M4 Chrome：模型管理、多凭据启用、真实问答与 PDF/Markdown 引用、取消和移动端。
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
  ownerEmail = `m4-browser-user-${suffix}@example.org`,
  adminEmail = `m4-browser-admin-${suffix}@example.org`,
  password = "m3-browser-fixture-secret",
  prefix = env.REDIS_PREFIX || "researchhub:",
  base = "http://127.0.0.1:5174";
// 模拟复验的图片单独放入忽略目录，避免覆盖真实模型验收证据。
const screenshotPath = (name) =>
  path.join(root, process.env.M4_TEST_MOCK === "1" ? ".run" : "docs/images", name);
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
const docIds = [],
  profileIds = [];
let selectedChatBefore;
async function cleanup() {
  if (selectedChatBefore)
    sql(`UPDATE ai_model_selection SET profile_id='${selectedChatBefore}' WHERE kind='CHAT'`);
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
      `DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id=${Number(uid)});DELETE FROM quota_ledger WHERE user_id=${Number(uid)};DELETE FROM ai_task WHERE user_id=${Number(uid)};DELETE FROM ai_quota_day WHERE user_id=${Number(uid)};DELETE FROM audit_log WHERE actor_id=${Number(uid)} OR target_user_id=${Number(uid)};DELETE FROM ai_conversation WHERE owner_id=${Number(uid)}`,
    );
    for (const doc of docIds) {
      const generation = sql(`SELECT generation FROM document_index WHERE document_id=${doc}`);
      if (generation)
        await fetch((env.AI_SERVICE_URL || "http://127.0.0.1:18100") + "/cleanup", {
          method: "POST",
          headers: { "Content-Type": "application/json", "X-Worker-Token": env.AI_WORKER_TOKEN },
          body: JSON.stringify({ documentId: doc, generation }),
        }).catch(() => {});
      const files = sql(`SELECT object_key FROM document_version WHERE document_id=${doc}`)
        .split("\n")
        .filter(Boolean);
      sql(
        `DELETE FROM document_chunk WHERE document_id=${doc};DELETE FROM vector_cleanup WHERE document_id=${doc};DELETE FROM document_cache_eviction WHERE document_id=${doc};DELETE FROM document_favorite WHERE document_id=${doc};DELETE FROM document_version WHERE document_id=${doc};DELETE FROM document WHERE id=${doc};DELETE FROM audit_log WHERE document_id=${doc}`,
      );
      for (const file of files) {
        fs.rmSync(path.join(root, ".data/documents", file), { force: true });
        sql(`DELETE FROM document_file_cleanup WHERE object_key='${file}'`);
      }
      rcli("DEL", prefix + "cache:doc:" + doc);
    }
    docIds.length = 0;
    sql(`DELETE FROM app_user WHERE id=${Number(uid)}`);
    const sessionSet = prefix + "auth:user:sessions:" + uid,
      tokens = rcli("SMEMBERS", sessionSet).split("\n").filter(Boolean);
    rcli(
      "DEL",
      sessionSet,
      ...tokens.map((t) => prefix + "auth:session:" + t),
      prefix + "rate:login:email:" + crypto.createHash("sha256").update(email).digest("hex"),
    );
    for (const pattern of [
      `${prefix}ai:quota:${uid}:*`,
      `${prefix}ai:chat:quota:${uid}:*`,
      `${prefix}rate:model:user:${uid}:*`,
      `${prefix}ai:idem:${uid}:*`,
    ]) {
      const keys = rcli("--scan", "--pattern", pattern).split("\n").filter(Boolean);
      if (keys.length) rcli("DEL", ...keys);
    }
  }
  for (const id of profileIds) sql(`DELETE FROM ai_model_profile WHERE id='${id}'`);
}
let browser,
  workerStopped = false;
const errors = [];
function startWorker() {
  const log = fs.openSync(path.join(root, ".run/worker-m4.log"), "a");
  const p = cp.spawn(
    path.join(root, "ai-service/.venv/bin/python"),
    [path.join(root, "ai-service/worker.py")],
    { cwd: root, env, stdio: ["ignore", log, log], detached: true },
  );
  p.unref();
  fs.closeSync(log);
  fs.writeFileSync(path.join(root, ".run/worker-m4.pid"), String(p.pid));
  workerStopped = false;
}
(async () => {
  try {
    const javaHome = cp
      .execFileSync("/usr/libexec/java_home", ["-v", "17"], { encoding: "utf8" })
      .trim();
    const log = fs.openSync(path.join(root, ".run/m4-browser-fixtures.log"), "w");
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
    const owner = await browser.newPage({ viewport: { width: 1500, height: 1100 } }),
      admin = await browser.newPage({ viewport: { width: 1500, height: 1100 } });
    for (const page of [owner, admin]) {
      page.on("pageerror", (e) => errors.push(e.message));
      page.on("console", (m) => {
        if (["error", "warning"].includes(m.type()))
          fs.appendFileSync(path.join(root, ".run/m4-browser-console.log"), m.text() + "\n");
      });
    }
    async function login(page, email) {
      await page.goto(base + "/login");
      await page.getByPlaceholder("name@lab.edu").fill(email);
      await page.getByPlaceholder("请输入密码", { exact: true }).fill(password);
      await page.getByRole("button", { name: "进入工作台" }).click();
      await page.waitForURL("**/dashboard");
    }
    async function csrf(page) {
      return (await page.context().cookies()).find((c) => c.name === "rh_csrf").value;
    }
    async function write(page, url, method, body) {
      return page.request.fetch(base + url, {
        method,
        headers: {
          Origin: base,
          "X-CSRF-Token": await csrf(page),
          "Content-Type": "application/json",
        },
        data: body,
      });
    }
    await login(owner, ownerEmail);
    await login(admin, adminEmail);
    await admin.goto(base + "/admin/models");
    await admin.getByRole("heading", { name: "模型 API 配置", exact: true }).waitFor();
    assert.equal((await owner.request.get(base + "/api/admin/models")).status(), 403);
    const before = await (await admin.request.get(base + "/api/admin/models")).json();
    const active = before.profiles.find((p) => p.kind === "CHAT" && p.active);
    assert.ok(active);
    selectedChatBefore = active.id;
    const rowFor = (name) => admin.getByRole("row").filter({ hasText: name });
    await rowFor(active.name).getByRole("button", { name: "测试连接", exact: true }).click();
    await admin
      .locator(".ant-modal-confirm-title")
      .filter({ hasText: "连接测试成功" })
      .waitFor({ timeout: 25000 });
    await admin.locator(".ant-modal-confirm .ant-btn-primary").click();
    const keys = [];
    for (const [i, vendor] of [
      [1, "DeepSeek"],
      [2, "硅基流动"],
    ]) {
      await admin.getByRole("button", { name: "添加模型配置" }).click();
      const modal = admin.getByRole("dialog", { name: "添加模型配置" });
      const name = `M4 备用配置 ${i} ${suffix}`;
      const secret = `sk-fixture-${suffix}-secret-${i}`;
      keys.push(secret);
      if (i === 1) {
        await modal.getByLabel("用途", { exact: true }).press("ArrowDown");
        await admin
          .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
          .getByText("Embedding 文本向量", { exact: true })
          .click();
        await modal.getByText("本地 Embedding（无需 API Key）", { exact: true }).waitFor();
        assert.equal(await modal.getByLabel("API Key", { exact: true }).count(), 0);
        await modal.getByLabel("用途", { exact: true }).press("ArrowDown");
        await admin
          .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
          .getByText("对话生成", { exact: true })
          .click();
        await modal.getByLabel("API Key", { exact: true }).waitFor();
      }
      await modal.getByLabel("配置名称", { exact: true }).fill(name);
      if (i === 1) await modal.getByLabel("单次最大输出 Token", { exact: true }).fill("131072");
      if (i === 2) {
        await modal.getByLabel("模型厂商", { exact: true }).press("ArrowDown");
        await admin
          .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
          .getByText(vendor, { exact: true })
          .click();
        await modal.getByLabel("模型名称", { exact: true }).fill("fixture-model");
      }
      await modal.getByLabel("API Key", { exact: true }).fill(secret);
      const [response] = await Promise.all([
        admin.waitForResponse(
          (r) => r.url().endsWith("/api/admin/models") && r.request().method() === "POST",
        ),
        modal.getByRole("button", { name: "保存配置" }).click(),
      ]);
      assert.equal(response.status(), 200);
      profileIds.push((await response.json()).id);
      await modal.waitFor({ state: "hidden" });
      await rowFor(name).getByRole("button", { name: "启用此配置" }).click();
      await rowFor(name).getByText("已启用", { exact: true }).waitFor();
      if (i === 1) {
        await rowFor(name).getByRole("button", { name: "编辑", exact: true }).click();
        const edit = admin.getByRole("dialog", { name: "编辑模型配置" });
        assert.equal(
          await edit.getByLabel("单次最大输出 Token", { exact: true }).inputValue(),
          "131072",
        );
        assert.equal(await edit.getByLabel("API Key", { exact: true }).inputValue(), "");
        await edit.getByLabel("单次最大输出 Token", { exact: true }).fill("65536");
        await edit.getByRole("button", { name: "保存配置" }).click();
        await edit.waitFor({ state: "hidden" });
        const saved = await (await admin.request.get(base + "/api/admin/models")).json();
        assert.equal(saved.profiles.find((p) => p.id === profileIds[0]).maxTokens, 65536);
      }
    }
    const listing = await (await admin.request.get(base + "/api/admin/models")).text();
    for (const key of keys) assert.ok(!listing.includes(key));
    await rowFor(active.name).getByRole("button", { name: "启用此配置" }).click();
    await rowFor(active.name).getByText("已启用", { exact: true }).waitFor();
    await admin.locator(".ant-message-notice").last().waitFor({ state: "hidden" });
    await admin.screenshot({ path: screenshotPath("m4-model-management.png"), fullPage: true });
    // 用合成 PDF/Markdown 验证完整页面流程，不触碰用户的已有资料。
    const pdfPath = path.join(root, ".run/m4-browser.pdf");
    cp.execFileSync(path.join(root, "ai-service/.venv/bin/python"), [
      "-c",
      "import pymupdf,sys;d=pymupdf.open();d.new_page().insert_text((65,70),'Synthetic Browser Paper. Experimental methodology.');d.new_page().insert_text((65,70),'Accuracy 87.3 percent. Training samples 1200. Latency 24 milliseconds.');d.save(sys.argv[1]);d.close()",
      pdfPath,
    ]);
    async function upload(title, name, mime, buffer) {
      const response = await owner.request.post(base + "/api/documents", {
        headers: { Origin: base, "X-CSRF-Token": await csrf(owner) },
        multipart: {
          metadata: {
            name: "metadata.json",
            mimeType: "application/json",
            buffer: Buffer.from(
              JSON.stringify({
                title,
                authors: "Synthetic fixture",
                publicationYear: 2026,
                description: "仅用于自动化验收",
                tags: ["M4"],
                revision: 1,
              }),
            ),
          },
          file: { name, mimeType: mime, buffer },
        },
      });
      assert.equal(response.status(), 201);
      const id = (await response.json()).document.id;
      docIds.push(id);
      return id;
    }
    const pdfTitle = "M4 合成指标论文 " + suffix,
      mdTitle = "M4 合成 Markdown " + suffix;
    const pdf = await upload(pdfTitle, "fixture.pdf", "application/pdf", fs.readFileSync(pdfPath));
    const md = await upload(
      mdTitle,
      "fixture.md",
      "text/markdown",
      Buffer.from(
        "# 合成研究记录\n\n这份资料只用于本机流程验收。\n\n## 实验结果\n\n本研究的样本数是 860，准确率为 91.2%。所有内容均为虚构的测试数据。\n\n" +
          "背景说明仅用于测试完整父级上下文，不应截断末尾表格。".repeat(50) +
          "\n\n| 末尾完整证据 | 数值 |\n| --- | --- |\n| 样本数 | 860 |\n| 特殊标记 | `<pos pad>` |\n\n原文记号 <raw_marker> 按文本显示。",
      ),
    );
    await owner.goto(base + "/chat?document=" + pdf);
    await owner.getByRole("heading", { name: "AI 科研问答", exact: true }).waitFor();
    async function index(title) {
      const box = owner.locator(".chatDocument").filter({ hasText: title });
      await box.getByRole("button", { name: "建立索引", exact: true }).click();
      await owner
        .getByRole("dialog", { name: "建立文档索引？" })
        .getByRole("button", { name: "建立索引", exact: true })
        .click();
      await box.getByText(/^(可用于问答|全文已入库)$/).waitFor({ timeout: 60000 });
      return box;
    }
    if (process.env.M4_TEST_MOCK === "1") {
      await owner.getByRole("combobox", { name: "回答模式" }).press("ArrowDown");
      await owner
        .locator(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")
        .getByText("仅检索演示（无模型费用）", { exact: true })
        .click();
    }
    const pdfBox = await index(pdfTitle);
    await pdfBox.getByRole("checkbox").check();
    if (await owner.getByRole("checkbox", { name: /允许将所选资料片段/ }).count())
      await owner.getByRole("checkbox", { name: /允许将所选资料片段/ }).check();
    await owner
      .getByRole("textbox", { name: "科研问题" })
      .fill("这份论文的准确率和样本数是多少？请给出原文引用。");
    await owner.getByRole("button", { name: "发送问题", exact: true }).click();
    await owner
      .locator(".chatAnswer")
      .last()
      .getByText("已完成", { exact: true })
      .waitFor({ timeout: 45000 });
    await owner.locator(".chatAnswer").last().getByText("87.3", { exact: false }).first().waitFor();
    const firstTaskId = await owner.locator(".chatAnswer").last().getAttribute("data-task-id");
    const firstDetail = await (
      await owner.request.get(base + "/api/ai/tasks/" + firstTaskId)
    ).json();
    const citationCode = firstDetail.citations.find((c) => c.page === 2).code;
    const binary = await owner.request.get(base + "/api/documents/" + pdf + "/content");
    assert.equal(binary.status(), 200);
    assert.equal((await binary.body()).subarray(0, 5).toString(), "%PDF-");
    await owner
      .getByRole("button", { name: "查看引用 " + citationCode, exact: true })
      .first()
      .click();
    await owner.locator(".pdfPreviewDrawer").waitFor();
    await owner.getByRole("spinbutton", { name: "PDF 页码" }).waitFor();
    await owner.waitForFunction(
      () => document.querySelector('input[aria-label=\"PDF 页码\"]')?.value === "2",
    );
    assert.equal(await owner.getByRole("spinbutton", { name: "PDF 页码" }).inputValue(), "2");
    await owner.screenshot({ path: screenshotPath("m4-pdf-citation.png") });
    await owner.locator(".pdfPreviewDrawer .ant-drawer-close").click();
    await owner.locator(".pdfPreviewDrawer").waitFor({ state: "hidden" });
    await owner.screenshot({ path: screenshotPath("m4-chat-real.png"), fullPage: true });
    const cid = (await (await owner.request.get(base + "/api/chat/conversations")).json())[0].id;
    await owner.reload();
    await owner
      .locator(".conversationList .conversationRow")
      .first()
      .getByRole("button")
      .first()
      .click();
    await owner.locator(".chatAnswer").getByText("已完成", { exact: true }).waitFor();
    assert.ok((await owner.locator(".chatAnswer").innerText()).includes("87.3"));
    // 无 Key/停用对话配置时明确展示模拟模式，不伪装生成。
    await rowFor(active.name).getByRole("button", { name: "停用", exact: true }).click();
    await rowFor(active.name).getByText("未启用", { exact: true }).waitFor();
    await owner.getByText("模拟模式 · 不调用对话模型", { exact: true }).waitFor({ timeout: 12000 });
    const mdBox = await index(mdTitle);
    await pdfBox.getByRole("checkbox").uncheck();
    await mdBox.getByRole("checkbox").check();
    await owner.getByRole("textbox", { name: "科研问题" }).fill("实验结果的样本数是多少？");
    await owner.getByRole("button", { name: "发送问题", exact: true }).click();
    await owner
      .locator(".chatAnswer")
      .last()
      .getByText("已完成", { exact: true })
      .waitFor({ timeout: 25000 });
    await owner
      .locator(".chatAnswer")
      .last()
      .getByRole("heading", { name: "模拟模式：证据检索演示" })
      .waitFor();
    await owner.locator(".chatAnswer").last().locator(".citationInline").last().click();
    await owner.locator(".markdownPreviewDrawer").waitFor();
    await owner.locator(".markdownPreviewDrawer .ant-drawer-close").click();
    const lastAnswer = owner.locator(".chatAnswer").last();
    await lastAnswer
      .locator(".evidenceCoverage")
      .getByText(/1\/1 份资料/)
      .waitFor();
    await lastAnswer.getByText("查看完整页/章节证据", { exact: true }).click();
    await lastAnswer.locator("table").getByText("末尾完整证据", { exact: true }).waitFor();
    await lastAnswer.locator("code").getByText("<pos pad>", { exact: true }).waitFor();
    assert.ok((await lastAnswer.locator(".citationSources").innerText()).includes("<raw_marker>"));
    await owner.setViewportSize({ width: 390, height: 844 });
    await owner.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await owner.setViewportSize({ width: 1500, height: 1100 });
    // 停止 Worker 后的排队问答，点击停止必须显式取消而不是只断开读取。
    const workerPid = Number(fs.readFileSync(path.join(root, ".run/worker-m4.pid"), "utf8"));
    process.kill(workerPid, "SIGTERM");
    workerStopped = true;
    await owner.waitForTimeout(1300);
    await owner.getByRole("textbox", { name: "科研问题" }).fill("这条排队任务用于验证取消。");
    await owner.getByRole("button", { name: "发送问题", exact: true }).click();
    await owner.locator(".chatAnswer").last().getByRole("button", { name: "停止生成" }).click();
    await owner
      .locator(".chatAnswer")
      .last()
      .getByText("已取消", { exact: true })
      .waitFor({ timeout: 10000 });
    startWorker();
    // 恢复真正的管理员配置，退出测试时保留可用服务。
    await rowFor(active.name).getByRole("button", { name: "启用此配置" }).click();
    await rowFor(active.name).getByText("已启用", { exact: true }).waitFor();
    const detail = await (await owner.request.get(base + "/api/documents/" + pdf)).json();
    const deleted = await write(
      owner,
      "/api/documents/" + pdf + "?revision=" + detail.document.revision,
      "DELETE",
    );
    assert.equal(deleted.status(), 200);
    assert.equal(
      (
        await owner.request.get(
          base +
            "/api/ai/tasks/" +
            (await (await owner.request.get(base + "/api/chat/conversations/" + cid)).json())
              .turns[0].taskId,
        )
      ).status(),
      410,
    );
    await owner.setViewportSize({ width: 390, height: 844 });
    await owner.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await owner.screenshot({ path: screenshotPath("m4-chat-mobile.png"), fullPage: true });
    await admin.setViewportSize({ width: 390, height: 844 });
    await admin.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await admin.screenshot({ path: screenshotPath("m4-model-mobile.png"), fullPage: true });
    assert.deepEqual(errors, []);
    console.log(
      "PASS: Chrome 模型配置/多厂商凭据/启用切换/编辑保留密钥/脱敏/连接测试；" +
        (process.env.M4_TEST_MOCK === "1" ? "MOCK 检索演示" : "真实 PDF 问答") +
        "和第2页引用；Markdown引用、无Key模拟、刷新历史、显式取消、源撤权与390px布局",
    );
  } catch (error) {
    if (browser)
      for (const [i, c] of browser.contexts().entries())
        for (const page of c.pages())
          await page
            .screenshot({ path: path.join(root, `.run/m4-browser-error-${i}.png`) })
            .catch(() => {});
    throw error;
  } finally {
    if (workerStopped) startWorker();
    if (browser) await browser.close();
    await cleanup();
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
