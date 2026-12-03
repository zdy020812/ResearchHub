// M2 真实浏览器验收：临时账号 + 合成文件，不发送邮件，不触碰已有文档。
const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  cp = require("child_process"),
  crypto = require("crypto"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  env = { ...process.env };
for (const line of fs.readFileSync(path.join(root, ".env"), "utf8").split("\n"))
  if (line && !line.startsWith("#")) {
    const i = line.indexOf("=");
    env[line.slice(0, i)] = line.slice(i + 1).replace(/^['"]|['"]$/g, "");
  }
const suffix = crypto.randomUUID().slice(0, 8),
  adminEmail = `m2-admin-${suffix}@example.org`,
  userEmail = `m2-user-${suffix}@example.org`,
  password = "m2-temporary-secret";
const externalLink = `https://example.org/researchhub-preview-link-${suffix}`;
fs.mkdirSync(path.join(root, ".run"), { recursive: true });
const mysql = process.env.MYSQL_CLI || "/usr/local/mysql/bin/mysql",
  redis = process.env.REDIS_CLI || "/opt/homebrew/bin/redis-cli";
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
const storage = path.resolve(
  root,
  "backend",
  env.DOCUMENT_STORAGE_ROOT || "../.data/documents",
);
function cleanup() {
  for (const email of [adminEmail, userEmail]) {
    const uid = sql(`SELECT id FROM app_user WHERE email='${email}'`);
    if (!uid) continue;
    const docs = sql(`SELECT id FROM document WHERE owner_id=${Number(uid)}`)
      .split("\n")
      .filter(Boolean);
    for (const id of docs) {
      const keys = sql(
        `SELECT object_key FROM document_version WHERE document_id=${Number(id)}`,
      )
        .split("\n")
        .filter(Boolean);
      for (const key of keys) {
        assert.match(key, /^[a-f0-9-]{36}\.(pdf|md)$/);
        sql(`DELETE FROM document_file_cleanup WHERE object_key='${key}'`);
        fs.rmSync(path.join(storage, key), { force: true });
      }
      sql(
        `DELETE FROM document_cache_eviction WHERE document_id=${Number(id)};DELETE FROM document_favorite WHERE document_id=${Number(id)};DELETE FROM document_version WHERE document_id=${Number(id)};DELETE FROM audit_log WHERE document_id=${Number(id)};DELETE FROM document WHERE id=${Number(id)}`,
      );
      for (const key of rcli(
        "--scan",
        "--pattern",
        prefix + `cache:doc:${id}:v:*`,
      )
        .split("\n")
        .filter(Boolean))
        rcli("DEL", key);
    }
    const set = prefix + "auth:user:sessions:" + uid;
    const tokens = rcli("SMEMBERS", set).split("\n").filter(Boolean);
    rcli(
      "DEL",
      set,
      ...tokens.map((t) => prefix + "auth:session:" + t),
      prefix +
        "rate:login:email:" +
        crypto.createHash("sha256").update(email).digest("hex"),
    );
    sql(
      `DELETE FROM audit_log WHERE actor_id=${Number(uid)} OR target_user_id=${Number(uid)};DELETE FROM app_user WHERE id=${Number(uid)}`,
    );
  }
}
function pdf() {
  const count = 12,
    objects = [
      "<< /Type /Catalog /Pages 2 0 R /Names << /Dests << /Names [(page-five) [12 0 R /XYZ null 500 null]] >> >> >>",
      `<< /Type /Pages /Kids [${Array.from({ length: count }, (_, i) => `${4 + i * 2} 0 R`).join(" ")}] /Count ${count} >>`,
      "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ];
  for (let i = 0; i < count; i++) {
    const pageId = 4 + i * 2,
      landscape = i === 4,
      small = i === 9;
    const box = landscape
      ? "0 0 842 595"
      : small
        ? "0 0 420 595"
        : "0 0 595 842";
    const linkText =
      i === 0
        ? "BT /F1 16 Tf 35 700 Td (Open external reference) Tj 0 -60 Td (Go to page 12) Tj 0 -60 Td (Named destination: page 5) Tj ET"
        : i === 5
          ? "BT /F1 16 Tf 35 700 Td (Rotated external reference) Tj ET"
          : "";
    const stream = `BT /F1 18 Tf 35 ${landscape || small ? 530 : 760} Td (ResearchHub continuous preview - page ${i + 1}) Tj ET\n${linkText}`;
    objects.push(
      `<< /Type /Page /Parent 2 0 R /MediaBox [${box}] ${i === 5 ? "/Rotate 90" : ""} ${i === 0 ? "/Annots [28 0 R 29 0 R 30 0 R 31 0 R]" : i === 5 ? "/Annots [32 0 R]" : ""} /Resources << /Font << /F1 3 0 R >> >> /Contents ${pageId + 1} 0 R >>`,
      `<< /Length ${stream.length} >>\nstream\n${stream}\nendstream`,
    );
  }
  objects.push(
    `<< /Type /Annot /Subtype /Link /Rect [35 690 330 720] /Border [0 0 0] /A << /S /URI /URI (${externalLink}) >> >>`,
    "<< /Type /Annot /Subtype /Link /Rect [35 630 330 660] /Border [0 0 0] /Dest [26 0 R /XYZ null 760 null] >>",
    "<< /Type /Annot /Subtype /Link /Rect [35 570 330 600] /Border [0 0 0] /Dest (page-five) >>",
    "<< /Type /Annot /Subtype /Link /Rect [35 510 330 540] /A << /S /URI /URI (javascript:alert\\(1\\)) >> >>",
    `<< /Type /Annot /Subtype /Link /Rect [35 690 330 720] /QuadPoints [35 720 330 720 35 690 330 690] /Border [0 0 0] /A << /S /URI /URI (${externalLink}) >> >>`,
  );
  let output = "%PDF-1.4\n";
  const offsets = [];
  objects.forEach((v, i) => {
    offsets.push(Buffer.byteLength(output));
    output += `${i + 1} 0 obj\n${v}\nendobj\n`;
  });
  const xref = Buffer.byteLength(output);
  output +=
    `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n` +
    offsets.map((v) => String(v).padStart(10, "0") + " 00000 n \n").join("") +
    `trailer\n<< /Size ${objects.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF`;
  return Buffer.from(output);
}
const longHeading =
  "补充章节 1：" + "长章节标题的完整内容与阅读定位。".repeat(8);
const markdown = Buffer.from(
  "# M2 Markdown Preview\n\nSynthetic research note.\n\n| Model | Score |\n| --- | --- |\n| Baseline | 0.8 |\n\n<script>window.__m2Injected = true</script>\n\n![external](https://example.org/m2-external-image.png)\n\n" +
    `[显式目录](#feilun-data-interview) · [旧式目录](#legacy-anchor) · [中文目录](#中文-加粗-标题) · [重复标题目录](#重复标题-1) · [不存在的目录](#missing-target) · [外部参考](${externalLink}) · [相对文件](./other.md) · [危险链接](javascript:alert%281%29)\n\n脚注测试[^note]\n\n` +
    "阅读内容，用于验证面板内的长文档定位。\n\n".repeat(18) +
    '<a id="feilun-data-interview"></a>\n\n## 显式锚点对应正文\n\n' +
    "显式锚点的正文。\n\n".repeat(18) +
    "<a name='legacy-anchor'></a>\n\n## 旧式锚点对应正文\n\n" +
    "旧式锚点的正文。\n\n".repeat(18) +
    "## 中文 **加粗** 标题\n\n中文标题内容。\n\n## 重复标题\n\n第一处。\n\n" +
    "重复标题之间的内容。\n\n".repeat(18) +
    '## 重复标题\n\n第二处。\n\n[^note]: 脚注的完整说明。\n\n<a id="unsafe-anchor" onclick="window.__m2Injected=true"></a>\n\n' +
    "### 三级章节\n\n正文。\n\n#### 四级章节\n\n正文。\n\n##### 五级章节\n\n正文。\n\n###### 六级章节\n\n正文。\n\n```md\n# 代码里的标题不进目录\n```\n\n" +
    Array.from(
      { length: 30 },
      (_, index) =>
        `## ${index === 0 ? longHeading : `补充章节 ${index + 1}`}\n\n用于验证长目录独立滚动与当前章节自动定位。\n\n`,
    ).join(""),
);
const editedNoteTitle =
  "论文阅读笔记 · 已整理 —— 从资料整理到实验复现：面向实验室科研协作的知识组织、证据追溯与研究方法评估";
const fullDescription =
  "研究背景\n" +
  "本文讨论科研资料整理与协作中的实际问题，给出方法、实验设置与结果分析，说明如何通过完整描述快速判断资料是否适合当前研究。".repeat(
    10,
  ) +
  "\n\n方法与结论\n" +
  "实验覆盖多个场景，并保留原始结果以便复现。".repeat(8) +
  "\n\n<script>window.__descriptionInjected=true</script>\nhttps://example.org/" +
  "long-reference-".repeat(14) +
  "\n描述结束：所有段落均应完整保留。";
let browser;
const errors = [];
(async () => {
  try {
    const log = fs.openSync(
      path.join(root, ".run/m2-browser-fixtures.log"),
      "w",
    );
    const javaHome = fs.existsSync("/usr/libexec/java_home")
      ? cp
          .execFileSync("/usr/libexec/java_home", ["-v", "17"], {
            encoding: "utf8",
          })
          .trim()
      : env.JAVA_HOME;
    for (const email of [adminEmail, userEmail])
      cp.execFileSync(
        path.join(javaHome, "bin/java"),
        [
          "-jar",
          path.join(root, "backend/target/researchhub-backend-0.1.0.jar"),
          "--init-admin=" + email,
        ],
        {
          cwd: root,
          env: { ...env, ADMIN_INIT_PASSWORD: password },
          stdio: ["ignore", log, log],
          timeout: 45000,
        },
      );
    fs.closeSync(log);
    sql(`UPDATE app_user SET role=0 WHERE email='${userEmail}'`);
    browser = await chromium.launch({
      channel: process.env.BROWSER_CHANNEL || "chrome",
      headless: true,
    });
    const user = await browser.newPage({
        viewport: { width: 1440, height: 1000 },
      }),
      admin = await browser.newPage({
        viewport: { width: 1440, height: 1000 },
      });
    const external = [];
    for (const p of [user, admin]) {
      p.on("pageerror", (e) => errors.push(e.message));
      p.on("request", (r) => {
        if (r.url().includes("m2-external-image")) external.push(r.url());
      });
    }
    const base = "http://127.0.0.1:5174";
    const out =
      process.env.BROWSER_OUTPUT_DIR || path.join(root, "docs/images");
    fs.mkdirSync(out, { recursive: true });
    await user
      .context()
      .route("https://example.org/researchhub-preview-link-*", (route) =>
        route.fulfill({
          contentType: "text/html",
          body: "<title>External reference test</title><p>Controlled external destination</p>",
        }),
      );
    async function checkExternal(link) {
      const source = user.url();
      const [popup] = await Promise.all([
        user.waitForEvent("popup"),
        link.click(),
      ]);
      await popup.waitForURL(externalLink);
      await popup.getByText("Controlled external destination").waitFor();
      assert.equal(await popup.evaluate(() => window.opener), null);
      assert.equal(user.url(), source);
      await popup.close();
    }
    async function login(page, email) {
      await page.goto(base + "/login");
      await page.getByPlaceholder("name@lab.edu").fill(email);
      await page.getByPlaceholder("请输入密码", { exact: true }).fill(password);
      await page.getByRole("button", { name: "进入工作台" }).click();
      await page.waitForURL("**/dashboard");
    }
    async function upload(
      page,
      title,
      name,
      buffer,
      publicDoc = false,
      description = "",
    ) {
      await page
        .getByRole("button", {
          name: new RegExp(publicDoc ? "导入公共文档" : "上传文档"),
        })
        .click();
      const modal = page.getByRole("dialog");
      await modal.locator("input[type=file]").setInputFiles({
        name,
        mimeType: name.endsWith(".pdf") ? "application/pdf" : "text/markdown",
        buffer,
      });
      await modal.getByLabel("标题", { exact: true }).fill(title);
      await modal
        .getByLabel("作者", { exact: true })
        .fill("ResearchHub synthetic fixture");
      await modal.getByLabel("描述", { exact: true }).fill(description);
      const tagInput = modal.getByRole("combobox", { name: "标签" });
      for (const tag of publicDoc
        ? ["公共标签"]
        : name.endsWith(".pdf")
          ? ["PDF标签"]
          : ["RAG", "笔记标签"]) {
        await tagInput.fill(tag);
        await tagInput.press("Enter");
      }
      if (publicDoc) await modal.getByRole("checkbox").check();
      const pending = page.waitForResponse(
        (r) =>
          r.request().method() === "POST" &&
          r
            .url()
            .endsWith(publicDoc ? "/api/admin/documents" : "/api/documents"),
      );
      await modal.getByRole("button", { name: "确认上传" }).click();
      const response = await pending;
      if (response.status() !== 201)
        throw Error("upload " + response.status() + (await response.text()));
      await modal.waitFor({ state: "hidden" });
      return (await response.json()).document.id;
    }
    async function card(page, title) {
      const c = page.locator(".documentCard").filter({
        has: page.getByRole("button", { name: title, exact: true }),
      });
      await c.waitFor();
      await page.locator(".ant-spin-spinning").waitFor({ state: "hidden" });
      return c;
    }
    await login(user, userEmail);
    await user
      .getByRole("link", { name: "资料库", exact: true })
      .first()
      .click();
    await user.getByText("还没有文档，上传第一篇论文或笔记吧").waitFor();
    const mdId = await upload(
      user,
      "论文阅读笔记",
      "note.md",
      markdown,
      false,
      fullDescription,
    );
    let note = await card(user, "论文阅读笔记");
    await note.getByRole("button", { name: "收藏", exact: true }).click();
    await note.getByRole("button", { name: "取消收藏", exact: true }).waitFor();
    await note.getByRole("button", { name: /编\s*辑/ }).click();
    await user
      .getByRole("dialog")
      .getByLabel("标题", { exact: true })
      .fill(editedNoteTitle);
    await user
      .getByRole("dialog")
      .getByRole("button", { name: /保\s*存/ })
      .click();
    await user.getByRole("dialog").waitFor({ state: "hidden" });
    note = await card(user, editedNoteTitle);
    await user
      .locator(".ant-message-notice")
      .last()
      .waitFor({ state: "hidden" });
    // 长描述详情不展开卡片，关闭后保留查询、标签、收藏开关和页面位置。
    const summarySearch = user.getByPlaceholder("搜索标题、作者或描述");
    await summarySearch.fill("论文阅读笔记");
    await summarySearch.press("Enter");
    await user.getByRole("switch", { name: "仅看收藏" }).click();
    const summaryTag = user.getByRole("combobox", { name: "按标签筛选" });
    await summaryTag.click();
    await user
      .locator(
        ".ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option-content",
      )
      .filter({ hasText: /^RAG$/ })
      .click();
    await user.setViewportSize({ width: 1440, height: 700 });
    const readMore = note.getByRole("button", {
      name: "查看完整描述",
      exact: true,
    });
    await user.evaluate(() =>
      window.scrollTo(0, document.documentElement.scrollHeight),
    );
    await readMore.scrollIntoViewIfNeeded();
    const listScroll = await user.evaluate(() => scrollY),
      cardHeight = (await note.boundingBox()).height;
    await readMore.click();
    let details = user.locator(".documentDetailsDrawer");
    await details
      .getByRole("heading", { name: editedNoteTitle, exact: true })
      .waitFor();
    assert.equal(
      await details.locator(".documentFullDescription").textContent(),
      fullDescription,
    );
    assert.equal(
      await details
        .locator(".documentFullDescription")
        .evaluate((el) => getComputedStyle(el).whiteSpace),
      "pre-wrap",
    );
    assert.equal(
      await user.evaluate(() => window.__descriptionInjected),
      undefined,
    );
    const detailBody = details.locator(".ant-drawer-body");
    await detailBody.hover({ position: { x: 80, y: 120 } });
    await user.mouse.wheel(0, 900);
    await user.waitForFunction(
      () =>
        document.querySelector(".documentDetailsDrawer .ant-drawer-body")
          .scrollTop > 0,
    );
    assert.equal(await user.evaluate(() => scrollY), listScroll);
    await detailBody.evaluate((el) => {
      el.scrollTop = 0;
    });
    await details.evaluate((el) =>
      Promise.all(
        el
          .getAnimations({ subtree: true })
          .filter((a) => a.effect?.getComputedTiming().iterations !== Infinity)
          .map((a) => a.finished.catch(() => {})),
      ),
    );
    await user.screenshot({
      path: path.join(out, "document-description-desktop.png"),
    });
    await details
      .locator(".documentDetailsFooter")
      .getByRole("button", { name: /关\s*闭/, exact: true })
      .click();
    await details.waitFor({ state: "hidden" });
    assert.ok(Math.abs((await user.evaluate(() => scrollY)) - listScroll) < 2);
    assert.ok(Math.abs((await note.boundingBox()).height - cardHeight) < 1);
    assert.equal(await summarySearch.inputValue(), "论文阅读笔记");
    assert.equal(
      await user
        .getByRole("switch", { name: "仅看收藏" })
        .getAttribute("aria-checked"),
      "true",
    );
    assert.equal(
      await user
        .locator(".libraryTools .ant-select-selection-item")
        .textContent(),
      "RAG",
    );
    await user.setViewportSize({ width: 390, height: 844 });
    await readMore.click();
    details = user.locator(".documentDetailsDrawer");
    await details
      .getByRole("heading", { name: editedNoteTitle, exact: true })
      .waitFor();
    await details.evaluate((el) =>
      Promise.all(
        el
          .getAnimations({ subtree: true })
          .filter((a) => a.effect?.getComputedTiming().iterations !== Infinity)
          .map((a) => a.finished.catch(() => {})),
      ),
    );
    assert.ok(
      await details.evaluate((el) =>
        el.classList.contains("ant-drawer-bottom"),
      ),
    );
    assert.equal(
      await details.locator(".documentFullDescription").textContent(),
      fullDescription,
    );
    assert.ok(
      await details
        .locator(".ant-drawer-body")
        .evaluate((el) => el.scrollWidth <= el.clientWidth),
    );
    await user.waitForFunction(() => {
      const footer = document.querySelector(".documentDetailsDrawer .ant-drawer-footer")?.getBoundingClientRect();
      return footer && footer.top >= 0 && footer.bottom <= window.innerHeight + 1;
    });
    await user.screenshot({
      path: path.join(out, "document-description-mobile.png"),
    });
    await user.setViewportSize({ width: 1440, height: 1000 });
    await user.waitForFunction(() =>
      document
        .querySelector(".documentDetailsDrawer")
        .classList.contains("ant-drawer-right"),
    );
    await details
      .getByRole("button", { name: "预览原文", exact: true })
      .click();
    await user
      .getByRole("heading", { name: "M2 Markdown Preview", exact: true })
      .waitFor();
    assert.equal(await user.evaluate(() => window.__m2Injected), undefined);
    assert.equal(external.length, 0);
    const originalUrl = user.url();
    const originalTabCount = user.context().pages().length;
    let navigations = 0;
    user.on("framenavigated", (frame) => {
      if (frame === user.mainFrame()) navigations++;
    });
    const outline = user.locator(".markdownToc");
    await outline.getByRole("navigation", { name: "文档目录" }).waitFor();
    assert.equal(await outline.getByRole("button").count(), 40);
    assert.equal(
      await outline
        .getByRole("button", { name: longHeading, exact: true })
        .getAttribute("title"),
      longHeading,
    );
    assert.equal(
      await outline
        .getByRole("button", { name: "代码里的标题不进目录", exact: true })
        .count(),
      0,
    );
    assert.equal(
      await outline
        .getByRole("button", { name: "Footnotes", exact: true })
        .count(),
      0,
    );
    assert.equal(
      await outline
        .getByRole("button", { name: "三级章节", exact: true })
        .getAttribute("data-level"),
      "3",
    );
    assert.equal(
      await outline
        .getByRole("button", { name: "六级章节", exact: true })
        .getAttribute("data-level"),
      "6",
    );
    async function waitForMarkdownPosition(target) {
      await user.waitForFunction((selector) => {
        const destination = document.querySelector(selector);
        const body = document.querySelector(
          ".markdownPreviewDrawer .ant-drawer-body",
        );
        const inset =
          (document
            .querySelector(".markdownMobileTools")
            ?.getBoundingClientRect().height || 0) + 16;
        if (!destination || !body) return false;
        const offset =
          destination.getBoundingClientRect().top -
          body.getBoundingClientRect().top;
        const wanted = Math.max(
          0,
          Math.min(
            body.scrollHeight - body.clientHeight,
            body.scrollTop + offset - inset,
          ),
        );
        return (
          Math.abs(body.scrollTop - wanted) < 3 &&
          offset >= 0 &&
          offset < body.clientHeight
        );
      }, target);
    }
    await outline
      .getByRole("button", { name: "旧式锚点对应正文", exact: true })
      .focus();
    await user.keyboard.press("Enter");
    await waitForMarkdownPosition(
      'h2[data-markdown-anchor="旧式锚点对应正文"]',
    );
    await user.waitForFunction(
      () =>
        document.querySelector('.markdownToc [aria-current="location"]')
          ?.textContent === "旧式锚点对应正文",
    );
    // 正文独立滚动时，目录高亮必须自行跟随。
    await user
      .locator('h2[data-markdown-anchor="中文-加粗-标题"]')
      .evaluate((element) => {
        const body = element.closest(".ant-drawer-body");
        body.scrollTo({
          top:
            body.scrollTop +
            element.getBoundingClientRect().top -
            body.getBoundingClientRect().top -
            16,
          behavior: "instant",
        });
      });
    await user.waitForFunction(
      () =>
        document.querySelector('.markdownToc [aria-current="location"]')
          ?.textContent === "中文 加粗 标题",
    );
    const readerBody = user.locator(".markdownPreviewDrawer .ant-drawer-body");
    const readerBeforeTocScroll = await readerBody.evaluate(
      (element) => element.scrollTop,
    );
    await outline.getByRole("navigation").hover();
    await user.mouse.wheel(0, 800);
    await user.waitForFunction(
      () => document.querySelector(".markdownTocList").scrollTop > 50,
    );
    assert.ok(
      Math.abs(
        (await readerBody.evaluate((element) => element.scrollTop)) -
          readerBeforeTocScroll,
      ) < 2,
    );
    await user
      .locator('h2[data-markdown-anchor="补充章节-30"]')
      .evaluate((element) => {
        const body = element.closest(".ant-drawer-body");
        body.scrollTo({ top: body.scrollHeight, behavior: "instant" });
      });
    await user.waitForFunction(() => {
      const selected = document.querySelector(
        '.markdownToc [aria-current="location"]',
      );
      const list = document.querySelector(".markdownTocList");
      if (!selected || !list || selected.textContent !== "补充章节 30")
        return false;
      const item = selected.getBoundingClientRect(),
        parent = list.getBoundingClientRect();
      return item.top >= parent.top - 1 && item.bottom <= parent.bottom + 1;
    });
    await outline
      .getByRole("button", { name: "补充章节 30", exact: true })
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="补充章节-30"]');
    await user.waitForFunction(
      () =>
        document.querySelector('.markdownToc [aria-current="location"]')
          ?.textContent === "补充章节 30",
    );
    await outline
      .getByRole("button", { name: "M2 Markdown Preview", exact: true })
      .click();
    await waitForMarkdownPosition(
      'h1[data-markdown-anchor="m2-markdown-preview"]',
    );
    await user.screenshot({ path: path.join(out, "markdown-toc-desktop.png") });
    async function startNavigationTrace() {
      await user.evaluate(() => {
        const body = document.querySelector(
          ".markdownPreviewDrawer .ant-drawer-body",
        );
        const list = document.querySelector(".markdownTocList");
        const trace = (window.__readerNavigationTrace = {
          selections: [],
          positions: [],
          start: body.scrollTop,
        });
        const record = () => {
          const label = list.querySelector(
            '[aria-current="location"]',
          )?.textContent;
          if (label && trace.selections.at(-1) !== label)
            trace.selections.push(label);
        };
        const observer = new MutationObserver(record);
        observer.observe(list, {
          subtree: true,
          attributes: true,
          attributeFilter: ["aria-current"],
        });
        const scroll = () => trace.positions.push(body.scrollTop);
        body.addEventListener("scroll", scroll);
        window.__stopReaderTrace = () => {
          observer.disconnect();
          body.removeEventListener("scroll", scroll);
          return trace;
        };
      });
    }
    async function finishNavigationTrace() {
      // 多等几个绘制帧，覆盖到达后的原生 scroll 事件与目录高亮更新。
      await user.evaluate(
        () =>
          new Promise((resolve) => {
            let frames = 8;
            function next() {
              if (--frames <= 0) resolve();
              else requestAnimationFrame(next);
            }
            requestAnimationFrame(next);
          }),
      );
      return user.evaluate(() => window.__stopReaderTrace());
    }
    await outline
      .getByRole("button", { name: "补充章节 7", exact: true })
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="补充章节-7"]');
    await startNavigationTrace();
    await outline
      .getByRole("button", { name: "补充章节 16", exact: true })
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="补充章节-16"]');
    const distantTrace = await finishNavigationTrace();
    assert.deepEqual(distantTrace.selections, ["补充章节 16"]);
    const distantEnd = await readerBody.evaluate(
      (element) => element.scrollTop,
    );
    assert.equal(
      distantTrace.positions.some(
        (position) =>
          position > distantTrace.start + 2 && position < distantEnd - 2,
      ),
      false,
    );
    await user.locator(".markdownPreview").hover();
    await user.mouse.wheel(0, 220);
    await user.waitForFunction(
      () =>
        document.querySelector('.markdownToc [aria-current="location"]')
          ?.textContent !== "补充章节 16",
    );
    await outline
      .getByRole("button", { name: "中文 加粗 标题", exact: true })
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="中文-加粗-标题"]');
    await startNavigationTrace();
    await outline
      .getByRole("button", { name: "重复标题", exact: true })
      .first()
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="重复标题"]');
    const nearbyTrace = await finishNavigationTrace();
    assert.deepEqual(nearbyTrace.selections, ["重复标题"]);
    const nearbyEnd = await readerBody.evaluate((element) => element.scrollTop);
    assert.ok(
      nearbyTrace.positions.some(
        (position) =>
          position > nearbyTrace.start + 1 && position < nearbyEnd - 1,
      ),
    );
    await startNavigationTrace();
    await user.evaluate(() => {
      const buttons = Array.from(
        document.querySelectorAll(".markdownToc button"),
      );
      buttons.find((button) => button.textContent === "中文 加粗 标题").click();
      requestAnimationFrame(() =>
        buttons.find((button) => button.textContent === "补充章节 25").click(),
      );
    });
    await waitForMarkdownPosition('h2[data-markdown-anchor="补充章节-25"]');
    const rapidTrace = await finishNavigationTrace();
    assert.ok(
      rapidTrace.selections.every((label) =>
        ["中文 加粗 标题", "补充章节 25"].includes(label),
      ),
    );
    assert.equal(rapidTrace.selections.at(-1), "补充章节 25");
    // 正文滚轮打断短距离动画后，不得继续吸回原目标，且恢复实际章节高亮。
    await outline
      .getByRole("button", { name: "中文 加粗 标题", exact: true })
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="中文-加粗-标题"]');
    await user.locator(".markdownPreview").hover();
    await startNavigationTrace();
    await outline
      .getByRole("button", { name: "重复标题", exact: true })
      .first()
      .evaluate((button) => button.click());
    await user.mouse.wheel(0, -600);
    // 检查输入接管后的实际可见章节，不把滚轮增量写死为特定像素。
    await user.waitForFunction(() =>
      ["旧式锚点对应正文", "中文 加粗 标题"].includes(
        document.querySelector('.markdownToc [aria-current="location"]')
          ?.textContent,
      ),
    );
    const wheelTrace = await finishNavigationTrace();
    assert.notEqual(wheelTrace.selections.at(-1), "重复标题");
    await outline
      .getByRole("button", { name: "中文 加粗 标题", exact: true })
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="中文-加粗-标题"]');
    await startNavigationTrace();
    await outline
      .getByRole("button", { name: "重复标题", exact: true })
      .first()
      .evaluate((button) => button.click());
    await user.keyboard.press("PageUp");
    await user.waitForFunction(() =>
      ["旧式锚点对应正文", "中文 加粗 标题"].includes(
        document.querySelector('.markdownToc [aria-current="location"]')
          ?.textContent,
      ),
    );
    const keyboardTrace = await finishNavigationTrace();
    assert.notEqual(keyboardTrace.selections.at(-1), "重复标题");
    await user.emulateMedia({ reducedMotion: "reduce" });
    await outline
      .getByRole("button", { name: "中文 加粗 标题", exact: true })
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="中文-加粗-标题"]');
    await startNavigationTrace();
    await outline
      .getByRole("button", { name: "重复标题", exact: true })
      .first()
      .click();
    await waitForMarkdownPosition('h2[data-markdown-anchor="重复标题"]');
    const reducedTrace = await finishNavigationTrace();
    assert.deepEqual(reducedTrace.selections, ["重复标题"]);
    const reducedEnd = await readerBody.evaluate(
      (element) => element.scrollTop,
    );
    assert.equal(
      reducedTrace.positions.some(
        (position) =>
          position > reducedTrace.start + 1 && position < reducedEnd - 1,
      ),
      false,
    );
    await user.emulateMedia({ reducedMotion: "no-preference" });
    async function checkMarkdownJump(label, target) {
      await user
        .locator(".markdownPreview")
        .getByRole("link", { name: label, exact: true })
        .click();
      await waitForMarkdownPosition(target);
      assert.equal(user.url(), originalUrl);
      assert.equal(navigations, 0);
      assert.equal(user.context().pages().length, originalTabCount);
    }
    await checkMarkdownJump(
      "显式目录",
      '[data-markdown-anchor="feilun-data-interview"]',
    );
    await user.screenshot({ path: path.join(out, "markdown-anchor-jump.png") });
    await checkMarkdownJump(
      "旧式目录",
      '[data-markdown-anchor="legacy-anchor"]',
    );
    await checkMarkdownJump(
      "中文目录",
      '[data-markdown-anchor="中文-加粗-标题"]',
    );
    await checkMarkdownJump(
      "重复标题目录",
      '[data-markdown-anchor="重复标题-1"]',
    );
    await user
      .locator('.markdownPreview a[href="#user-content-fn-note"]')
      .click();
    await user.locator("#user-content-fn-note").waitFor();
    assert.equal(user.url(), originalUrl);
    await user.locator(".markdownPreview a[data-footnote-backref]").click();
    assert.equal(user.url(), originalUrl);
    await user
      .locator(".markdownPreview")
      .getByRole("link", { name: "不存在的目录", exact: true })
      .click();
    await user.getByText("未找到链接指向的文档位置", { exact: true }).waitFor();
    await user
      .locator(".markdownPreview")
      .getByRole("link", { name: "相对文件", exact: true })
      .click();
    await user
      .getByText("此链接无法在当前文档中打开", { exact: true })
      .waitFor();
    await user
      .locator(".markdownPreview")
      .getByRole("link", { name: "危险链接", exact: true })
      .click();
    assert.equal(await user.evaluate(() => window.__m2Injected), undefined);
    assert.equal(
      await user.locator('[data-markdown-anchor="unsafe-anchor"]').count(),
      0,
    );
    await checkExternal(
      user
        .locator(".markdownPreview")
        .getByRole("link", { name: "外部参考", exact: true }),
    );
    assert.equal(navigations, 0);
    await user.setViewportSize({ width: 390, height: 844 });
    await checkMarkdownJump(
      "显式目录",
      '[data-markdown-anchor="feilun-data-interview"]',
    );
    await user
      .locator(".ant-message-notice")
      .last()
      .waitFor({ state: "hidden" });
    await user.screenshot({
      path: path.join(out, "markdown-anchor-mobile.png"),
    });
    assert.equal(await outline.count(), 0);
    await user
      .getByRole("button", { name: "打开文档目录", exact: true })
      .click();
    const mobileOutline = user.locator(".markdownTocDrawer");
    await mobileOutline.getByRole("navigation", { name: "文档目录" }).waitFor();
    await user.waitForFunction(() => {
      const panel = document
        .querySelector(".markdownTocDrawer")
        ?.getBoundingClientRect();
      return (
        panel &&
        Math.abs(panel.bottom - window.innerHeight) < 2 &&
        panel.height > 200
      );
    });
    assert.equal(
      await user.locator(".markdownPreviewDrawer").evaluate((element) => {
        const bounds = element.getBoundingClientRect();
        return bounds.left >= -1 && bounds.right <= window.innerWidth + 1;
      }),
      true,
    );
    assert.equal(
      await mobileOutline.getByRole("navigation").getByRole("button").count(),
      40,
    );
    await user.screenshot({ path: path.join(out, "markdown-toc-mobile.png") });
    await mobileOutline
      .getByRole("button", { name: "中文 加粗 标题", exact: true })
      .click();
    await mobileOutline.waitFor({ state: "hidden" });
    await waitForMarkdownPosition('h2[data-markdown-anchor="中文-加粗-标题"]');
    assert.equal(
      await user
        .locator('h2[data-markdown-anchor="中文-加粗-标题"]')
        .evaluate(
          (element) =>
            element.getBoundingClientRect().top >=
            document
              .querySelector(".markdownMobileTools")
              .getBoundingClientRect().bottom,
        ),
      true,
    );
    assert.equal(user.url(), originalUrl);
    await user
      .getByRole("button", { name: "打开文档目录", exact: true })
      .click();
    await mobileOutline.waitFor();
    await user.keyboard.press("Escape");
    await mobileOutline.waitFor({ state: "hidden" });
    await user.locator(".markdownPreview").waitFor();
    assert.ok(await user.locator(".markdownMobileTools").isVisible());
    await user.screenshot({
      path: path.join(out, "markdown-toc-mobile-reading.png"),
    });
    await user.setViewportSize({ width: 1440, height: 1000 });
    await outline.waitFor();
    assert.equal(await outline.getByRole("button").count(), 40);
    await user.screenshot({ path: path.join(out, "m2-markdown-preview.png") });
    await user.locator(".ant-drawer-close").click();
    await user.locator(".ant-drawer-content").waitFor({ state: "hidden" });
    // 只替换本次临时文档的响应，验证无标题/加载失败不会保留上一份目录；不改磁盘文件。
    const contentPattern = `**/api/documents/${mdId}/content`;
    let fixtureText = "这是一篇没有章节标题的纯文本笔记。";
    const contentFixture = (route) =>
      route.fulfill({
        status: fixtureText === null ? 500 : 200,
        contentType: "text/markdown; charset=utf-8",
        body: fixtureText ?? "unavailable",
      });
    await user.route(contentPattern, contentFixture);
    await note.getByRole("button", { name: /预\s*览/ }).click();
    await user
      .locator(".markdownPreview")
      .getByText(fixtureText, { exact: true })
      .waitFor();
    assert.equal(await user.locator(".markdownToc").count(), 0);
    assert.equal(await user.locator(".markdownReaderLayout.hasToc").count(), 0);
    await user.locator(".markdownPreviewDrawer .ant-drawer-close").click();
    await user.locator(".markdownPreviewDrawer").waitFor({ state: "hidden" });
    fixtureText =
      "### 从三级标题开始\n\n短文档内容。\n\n##### 五级标题\n\n短文档结尾。";
    await note.getByRole("button", { name: /预\s*览/ }).click();
    await user.locator(".markdownPreview h3").waitFor();
    await outline
      .getByRole("button", { name: "从三级标题开始", exact: true })
      .waitFor();
    await user.waitForFunction(
      () =>
        document.querySelector('.markdownToc [aria-current="location"]')
          ?.textContent === "从三级标题开始",
    );
    assert.equal(await outline.getByRole("button").count(), 2);
    const padding = await outline
      .getByRole("button", { name: "从三级标题开始", exact: true })
      .evaluate((element) => getComputedStyle(element).paddingLeft);
    assert.equal(padding, "12px");
    await outline
      .getByRole("button", { name: "五级标题", exact: true })
      .click();
    assert.equal(
      await outline
        .getByRole("button", { name: "五级标题", exact: true })
        .getAttribute("aria-current"),
      "location",
    );
    await user.locator(".markdownPreviewDrawer .ant-drawer-close").click();
    await user.locator(".markdownPreviewDrawer").waitFor({ state: "hidden" });
    fixtureText = null;
    await note.getByRole("button", { name: /预\s*览/ }).click();
    await user
      .getByText("正文加载失败，请关闭后重试", { exact: true })
      .waitFor();
    assert.equal(await user.locator(".markdownToc").count(), 0);
    await user.locator(".markdownPreviewDrawer .ant-drawer-close").click();
    await user.locator(".markdownPreviewDrawer").waitFor({ state: "hidden" });
    await user.unroute(contentPattern, contentFixture);
    await summarySearch.fill("");
    await summarySearch.press("Enter");
    await user.getByRole("switch", { name: "仅看收藏" }).click();
    await user.locator(".libraryTools .ant-select").hover();
    await user.locator(".libraryTools .ant-select-clear").click();
    const pdfId = await upload(
      user,
      "实验方法论文（PDF）",
      "sample.pdf",
      pdf(),
      false,
      "用于验证连续阅读的简短描述。",
    );
    const paper = await card(user, "实验方法论文（PDF）");
    assert.equal(
      await paper
        .getByRole("button", { name: "查看完整描述", exact: true })
        .count(),
      0,
    );
    await user.screenshot({ path: path.join(out, "m2-private-library.png") });
    await paper.getByRole("button", { name: /预\s*览/ }).click();
    const region = user.getByRole("region", { name: "PDF 连续阅读区" });
    await user.locator('.pdfPage[data-page-number="1"] canvas').waitFor();
    await user
      .locator('.pdfPage[data-page-number="1"] .pdfPageLoading')
      .waitFor({ state: "hidden" });
    assert.ok((await user.locator(".pdfPage").count()) < 12);
    const links = user.locator(
      '.pdfPage[data-page-number="1"] .pdfLinkAnnotation',
    );
    assert.equal(await links.count(), 3); // javascript URL 不生成可点击区域。
    await checkExternal(links.first());
    await links.nth(1).click();
    await user.getByText("当前第 12 / 12 页", { exact: true }).waitFor();
    assert.equal(user.url(), originalUrl);
    const jumpInput = user.getByRole("spinbutton", { name: "PDF 页码" });
    await jumpInput.fill("1");
    await jumpInput.press("Enter");
    await links.nth(2).click();
    await user.getByText("当前第 5 / 12 页", { exact: true }).waitFor();
    await jumpInput.fill("6");
    await jumpInput.press("Enter");
    const rotatedLink = user.locator(
      '.pdfPage[data-page-number="6"] .pdfLinkAnnotation',
    );
    await rotatedLink.waitFor();
    await user
      .locator('.pdfPage[data-page-number="6"] .pdfPageLoading')
      .waitFor({ state: "hidden" });
    const box = await rotatedLink.boundingBox();
    assert.ok(box.height > box.width); // 90° 旋转后的标注坐标也随页面旋转。
    await checkExternal(rotatedLink);
    await user
      .locator(".ant-message-notice")
      .last()
      .waitFor({ state: "hidden" });
    await user.screenshot({ path: path.join(out, "pdf-link-annotation.png") });
    await user.setViewportSize({ width: 390, height: 844 });
    await rotatedLink.waitFor();
    await checkExternal(rotatedLink);
    await jumpInput.fill("1");
    await jumpInput.press("Enter");
    await links.nth(1).click();
    await user.getByText("当前第 12 / 12 页", { exact: true }).waitFor();
    await user.setViewportSize({ width: 1440, height: 1000 });
    await jumpInput.fill("1");
    await jumpInput.press("Enter");
    await user.getByText("当前第 1 / 12 页", { exact: true }).waitFor();
    await user.waitForFunction(() => {
      const toolbar = document.querySelector(".pdfToolbar");
      const canvas = document.querySelector(
        '.pdfPage[data-page-number="1"] canvas',
      );
      return (
        toolbar?.getBoundingClientRect().height < 60 &&
        canvas?.getBoundingClientRect().width > 800
      );
    });
    await user.evaluate(
      () =>
        new Promise((resolve) =>
          requestAnimationFrame(() => requestAnimationFrame(resolve)),
        ),
    );
    const toolbarTop = await user
      .locator(".pdfToolbar")
      .evaluate((el) => el.getBoundingClientRect().top);
    await region.hover();
    await user.mouse.wheel(0, 1150);
    await user.waitForFunction(() =>
      /当前第 [2-9]/.test(
        document.querySelector(".pdfCurrentPage")?.textContent || "",
      ),
    );
    assert.ok(
      Math.abs(
        (await user
          .locator(".pdfToolbar")
          .evaluate((el) => el.getBoundingClientRect().top)) - toolbarTop,
      ) < 2,
    );
    const pageInput = user.getByRole("spinbutton", { name: "PDF 页码" });
    await pageInput.fill("12");
    await pageInput.press("Enter");
    await user.getByText("当前第 12 / 12 页", { exact: true }).waitFor();
    await user
      .locator('.pdfPage[data-page-number="12"] .pdfPageLoading')
      .waitFor({ state: "hidden" });
    assert.equal(
      await user.locator('.pdfPage[data-page-number="1"]').count(),
      0,
    );
    assert.ok((await user.locator(".pdfPage").count()) < 12);
    await user
      .locator(".ant-message-notice")
      .last()
      .waitFor({ state: "hidden" });
    await user.screenshot({
      path: path.join(out, "pdf-continuous-reading.png"),
    });
    await pageInput.fill("3");
    await user.getByRole("button", { name: /跳\s*转/ }).click();
    await user.getByText("当前第 3 / 12 页", { exact: true }).waitFor();
    await pageInput.fill("999");
    await pageInput.press("Enter");
    await user.getByText("当前第 12 / 12 页", { exact: true }).waitFor();
    await pageInput.fill("5");
    await pageInput.press("Enter");
    await user.getByText("当前第 5 / 12 页", { exact: true }).waitFor();
    await user
      .locator('.pdfPage[data-page-number="5"] .pdfPageLoading')
      .waitFor({ state: "hidden" });
    await user.setViewportSize({ width: 390, height: 844 });
    await user.waitForFunction(() => {
      const panel = document
        .querySelector(".ant-drawer-content")
        ?.getBoundingClientRect();
      return panel && panel.left >= -1 && panel.right <= window.innerWidth + 1;
    });
    await user.waitForFunction(() => {
      const canvas = document.querySelector(
        '.pdfPage[data-page-number="5"] canvas',
      );
      const region = document.querySelector(".pdfScroll");
      return (
        canvas &&
        region &&
        canvas.getBoundingClientRect().width <= region.clientWidth
      );
    });
    await pageInput.fill("12");
    await user.getByRole("button", { name: /跳\s*转/ }).click();
    await user.getByText("当前第 12 / 12 页", { exact: true }).waitFor();
    await user
      .locator('.pdfPage[data-page-number="12"] .pdfPageLoading')
      .waitFor({ state: "hidden" });
    await user.screenshot({
      path: path.join(out, "pdf-continuous-mobile.png"),
    });
    await user.setViewportSize({ width: 1440, height: 1000 });
    await pageInput.fill("5");
    await pageInput.press("Enter");
    await user.getByText("当前第 5 / 12 页", { exact: true }).waitFor();
    await user
      .locator('.pdfPage[data-page-number="5"] .pdfPageLoading')
      .waitFor({ state: "hidden" });
    await user.screenshot({ path: path.join(out, "m2-pdf-preview.png") });
    await user.locator(".ant-drawer-close").click();
    await user.locator(".ant-drawer-content").waitFor({ state: "hidden" });
    const tagSearch = user.getByRole("combobox", { name: "按标签筛选" });
    await tagSearch.click();
    let dropdown = user.locator(
      ".ant-select-dropdown:not(.ant-select-dropdown-hidden)",
    );
    await dropdown
      .locator(".ant-select-item-option-content")
      .filter({ hasText: /^PDF标签$/ })
      .waitFor();
    await dropdown
      .locator(".ant-select-item-option-content")
      .filter({ hasText: /^RAG$/ })
      .click();
    await paper.waitFor({ state: "hidden" });
    await card(user, editedNoteTitle);
    await user.locator(".libraryTools .ant-select").hover();
    await user.locator(".libraryTools .ant-select-clear").click();
    await card(user, "实验方法论文（PDF）");
    await tagSearch.click();
    await tagSearch.fill("PDF");
    dropdown = user.locator(
      ".ant-select-dropdown:not(.ant-select-dropdown-hidden)",
    );
    await dropdown
      .locator(".ant-select-item-option-content")
      .filter({ hasText: /^PDF标签$/ })
      .waitFor();
    assert.equal(
      await dropdown
        .locator(".ant-select-item-option-content")
        .filter({ hasText: /^RAG$/ })
        .count(),
      0,
    );
    await tagSearch.fill("");
    await dropdown
      .locator(".ant-select-item-option-content")
      .filter({ hasText: /^RAG$/ })
      .waitFor();
    await dropdown.evaluate((el) =>
      Promise.all(
        el
          .getAnimations()
          .map((animation) => animation.finished.catch(() => {})),
      ),
    );
    await user.screenshot({ path: path.join(out, "library-tag-dropdown.png") });
    await tagSearch.press("Escape");
    await login(admin, adminEmail);
    await admin.goto(base + "/admin/library");
    await admin
      .getByRole("heading", { name: "公共知识库管理", exact: true })
      .waitFor();
    assert.equal(
      (await admin.request.get(base + `/api/documents/${mdId}`)).status(),
      404,
    );
    assert.equal(
      (
        await admin.request.get(base + `/api/documents/${mdId}/content`)
      ).status(),
      404,
    );
    const publicId = await upload(
      admin,
      "公共科研资料",
      "public.md",
      Buffer.from("# Public research note\n\nAuthorized synthetic fixture."),
      true,
      fullDescription,
    );
    let publicCard = await card(admin, "公共科研资料");
    await publicCard
      .getByRole("button", { name: "查看完整描述", exact: true })
      .click();
    await admin
      .locator(".documentDetailsDrawer .documentFullDescription")
      .waitFor();
    assert.equal(
      await admin
        .locator(".documentDetailsDrawer .documentFullDescription")
        .textContent(),
      fullDescription,
    );
    await admin
      .locator(".documentDetailsDrawer")
      .locator(".documentDetailsFooter")
      .getByRole("button", { name: /关\s*闭/, exact: true })
      .click();
    await admin.locator(".documentDetailsDrawer").waitFor({ state: "hidden" });
    await admin.screenshot({ path: path.join(out, "m2-public-admin.png") });
    await user.getByRole("tab", { name: "公共知识库", exact: true }).click();
    const visiblePublic = await card(user, "公共科研资料");
    await visiblePublic
      .getByRole("button", { name: "查看完整描述", exact: true })
      .click();
    await user
      .locator(".documentDetailsDrawer .documentFullDescription")
      .waitFor();
    assert.equal(
      await user
        .locator(".documentDetailsDrawer .documentFullDescription")
        .textContent(),
      fullDescription,
    );
    await user.keyboard.press("Escape");
    await user.locator(".documentDetailsDrawer").waitFor({ state: "hidden" });
    await user.screenshot({ path: path.join(out, "m2-public-library.png") });
    await tagSearch.click();
    dropdown = user.locator(
      ".ant-select-dropdown:not(.ant-select-dropdown-hidden)",
    );
    await dropdown
      .locator(".ant-select-item-option-content")
      .filter({ hasText: /^公共标签$/ })
      .waitFor();
    assert.equal(
      await dropdown
        .locator(".ant-select-item-option-content")
        .filter({ hasText: /^PDF标签$/ })
        .count(),
      0,
    );
    await tagSearch.press("Escape");

    await publicCard.getByRole("button", { name: /下\s*架/ }).click();
    await admin.getByRole("button", { name: /确\s*认/, exact: true }).click();
    await publicCard.getByText("已下架", { exact: true }).waitFor();
    assert.equal(
      (
        await user.request.get(base + `/api/documents/${publicId}/content`)
      ).status(),
      404,
    );
    await publicCard.getByRole("button", { name: /发\s*布/ }).click();
    await admin.getByRole("button", { name: /确\s*认/, exact: true }).click();
    await publicCard.getByRole("button", { name: /下\s*架/ }).waitFor();
    assert.equal(
      (
        await user.request.get(base + `/api/documents/${publicId}/content`)
      ).status(),
      200,
    );
    await user.getByRole("tab", { name: "我的文档" }).click();
    note = await card(user, editedNoteTitle);
    await note.getByRole("button", { name: /删\s*除/ }).click();
    await user
      .getByRole("dialog")
      .getByRole("button", { name: /删\s*除/ })
      .click();
    await note.waitFor({ state: "hidden" });
    assert.equal(
      (
        await user.request.get(base + `/api/documents/${mdId}/content`)
      ).status(),
      404,
    );
    await tagSearch.click();
    dropdown = user.locator(
      ".ant-select-dropdown:not(.ant-select-dropdown-hidden)",
    );
    await dropdown
      .locator(".ant-select-item-option-content")
      .filter({ hasText: /^PDF标签$/ })
      .waitFor();
    assert.equal(
      await dropdown
        .locator(".ant-select-item-option-content")
        .filter({ hasText: /^RAG$/ })
        .count(),
      0,
    );
    await tagSearch.press("Escape");
    assert.equal(errors.length, 0, errors.join("\n"));
    console.log(
      "PASS: real Markdown/PDF uploads; target-only TOC selection trace for 7-to-16 and nearby jumps; rapid navigation/wheel/PageUp/reduced-motion; 40-heading automatic TOC with hierarchy/long labels, independent scrolling and active-section tracking; mobile TOC/selection/Esc without shifting the reader; no-heading/short/error states; explicit/Chinese/duplicate heading anchors and footnotes without navigation; MD/PDF external links open isolated new tabs; PDF direct/named destinations and rotated/mobile link coordinates; conditional full-description entry; complete safe multiline details; desktop drawer/mobile bottom panel; preserved filters/favorites/scroll/card size; detail-to-original preview; public/user/admin details; favorite/edit/safe Markdown; continuous PDF scrolling/jumps/virtualization/mobile; tag filtering; ownership; public publishing; delete; no external images or page errors",
    );
  } catch (error) {
    console.error("Browser page errors:", errors);
    if (browser) {
      let i = 0;
      for (const context of browser.contexts())
        for (const page of context.pages()) {
          await page
            .screenshot({ path: path.join(root, `.run/m2-error-${i++}.png`) })
            .catch(() => {});
          console.error(
            (
              await page
                .locator("body")
                .innerText()
                .catch(() => "")
            ).slice(-2500),
          );
        }
    }
    throw error;
  } finally {
    if (browser) await browser.close();
    cleanup();
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
