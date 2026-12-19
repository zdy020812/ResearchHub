const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  base = process.env.M6_FRONTEND,
  backend = process.env.M6_BACKEND,
  temp = process.env.M6_TEMP;
if (!temp) throw new Error("Run with tests/m6_acceptance.py");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(fn) {
  for (let i = 0; i < 100; i++) {
    if (await fn()) return;
    await sleep(100);
  }
  throw new Error("HTML image condition timed out");
}
(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true }),
    errors = [],
    external = [];
  let alice, bob, admin;
  try {
    async function page() {
      const p = await browser.newPage({ viewport: { width: 1450, height: 1100 } });
      p.on("pageerror", (e) => errors.push(e.message));
      p.on("request", (r) => {
        if (new URL(r.url()).origin !== base) external.push(r.url());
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
    async function api(p, url, method = "GET", data, headers = {}) {
      const csrf = (await p.context().cookies()).find((c) => c.name === "rh_csrf")?.value;
      return p.request.fetch(backend + "/api" + url, {
        method,
        headers: { Origin: base, "X-CSRF-Token": csrf, ...headers },
        ...(data !== undefined ? { data } : {}),
      });
    }
    async function json(p, url, method = "GET", data, headers = {}) {
      const r = await api(p, url, method, data, headers);
      assert(r.ok(), await r.text());
      return r.json();
    }
    async function close(p) {
      await p.locator(".ant-drawer-open .ant-drawer-close").click();
      await p.locator(".ant-drawer-open").waitFor({ state: "hidden" });
    }
    alice = await page();
    bob = await page();
    admin = await page();
    await login(alice, process.env.M6_ALICE);
    await login(bob, process.env.M6_BOB);
    await login(admin, process.env.M6_ADMIN);
    // A real uploaded image, still protected by the existing image attachment rules.
    const csrf = (await alice.context().cookies()).find((c) => c.name === "rh_csrf").value;
    const upload = await alice.request.post(backend + "/api/community/images", {
      headers: { Origin: base, "X-CSRF-Token": csrf },
      multipart: {
        file: {
          name: "fixture.png",
          mimeType: "image/png",
          buffer: fs.readFileSync(path.join(root, "docs/images/m5-gpus-desktop.png")),
        },
      },
    });
    assert.equal(upload.status(), 201);
    const { url } = await upload.json();
    await alice.goto(base + "/community");
    await alice.getByRole("button", { name: "写笔记", exact: true }).click();
    const editor = alice.getByRole("dialog", { name: "写一篇科研笔记", exact: true }),
      input = editor.getByLabel("笔记正文", { exact: true });
    await editor.getByLabel("笔记标题", { exact: true }).fill("HTML 图片宽度验收");
    async function show(body) {
      await input.fill(body);
      await editor.getByRole("tab", { name: /预览/ }).click();
      await editor.locator(".communityMarkdown").waitFor();
    }
    async function write() {
      await editor.getByRole("tab", { name: /编写 Markdown/ }).click();
    }
    async function geometry(image) {
      await image.evaluate((i) => i.decode());
      return image.evaluate((i) => ({
        w: i.getBoundingClientRect().width,
        h: i.getBoundingClientRect().height,
        parent: i.parentElement.getBoundingClientRect().width,
        ratio: i.naturalWidth / i.naturalHeight,
        width: i.style.width,
        attributes: Array.from(i.attributes).map((a) => a.name),
      }));
    }
    async function proportional(image) {
      const d = await geometry(image);
      assert(d.w > 0 && d.w <= d.parent + 0.5);
      assert(Math.abs(d.w / d.h - d.ratio) < 0.01);
      return d;
    }
    const simple = `<img src="${url}" alt="半宽图片" width="50%" />`;
    await show(simple);
    let image = editor.locator(".communityMarkdown img");
    let d = await proportional(image);
    assert(Math.abs(d.w / d.parent - 0.5) < 0.01);
    assert.equal(d.width, "50%");
    await alice.screenshot({
      path: path.join(root, "docs/images/community-html-width-desktop.png"),
      fullPage: true,
      animations: "disabled",
    });
    await alice.setViewportSize({ width: 390, height: 844 });
    d = await proportional(image);
    assert(Math.abs(d.w / d.parent - 0.5) < 0.01);
    await alice.screenshot({
      path: path.join(root, "docs/images/community-html-width-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    await alice.setViewportSize({ width: 1450, height: 1100 });
    await write();
    await show(`图前 <IMG WIDTH='300' SRC='${url}' alt='像素图片'> 图后`);
    image = editor.locator(".communityMarkdown img");
    d = await proportional(image);
    assert(Math.abs(d.w - 300) < 0.5);
    assert((await editor.locator(".communityMarkdown").textContent()).includes("图前"));
    assert((await editor.locator(".communityMarkdown").textContent()).includes("图后"));
    await write();
    await show(`<img src="${url}" width=4096 height=1 style="width:1px;height:1px" />`);
    image = editor.locator(".communityMarkdown img");
    d = await proportional(image);
    assert.equal(d.width, "4096px");
    assert(!d.attributes.includes("height"));
    assert(d.w < 4096);
    await alice.setViewportSize({ width: 390, height: 844 });
    await proportional(image);
    await alice.setViewportSize({ width: 1450, height: 1100 });
    await write();
    // Not general HTML: script/style, handlers, srcset, CSS and remote images remain blocked.
    const unsafe = `<img src="${url}" alt="安全图片" width="25%" onload="window.communityXss=1" onerror="window.communityXss=2" srcset="https://example.org/leak.png 2x" style="position:fixed;width:1px;background:url(https://example.org/css.png)" />\n\n<img src="https://example.org/external.png" width="50%" />\n\n<img src="javascript:window.communityXss=3" width="50%" />\n\n<script>window.communityXss=4</script>\n\n<iframe src="https://example.org/frame"></iframe>\n\n<style>body{display:none}</style>`;
    await show(unsafe);
    image = editor.locator(".communityMarkdown img");
    assert.equal(await image.count(), 1);
    d = await proportional(image);
    assert.equal(d.width, "25%");
    assert(!d.attributes.some((a) => /^on|srcset|height$/i.test(a)));
    assert.equal(await alice.evaluate(() => window.communityXss), undefined);
    assert.equal(
      await editor
        .locator(".communityMarkdown script,.communityMarkdown iframe,.communityMarkdown style")
        .count(),
      0,
    );
    assert.deepEqual(external, []);
    await write();
    await show(
      `![原有Markdown](${url})\n\n\`<img src="${url}" width="50%" />\`\n\n\`\`\`html\n<img src="${url}" width="300" />\n\`\`\``,
    );
    assert.equal(await editor.locator(".communityMarkdown img").count(), 1);
    assert.equal(await editor.locator(".communityMarkdown code").count(), 2);
    await write();
    for (const width of ["0", "-1", "101%", "999999", "expression(alert(1))", "calc(100% - 1px)"]) {
      await show(`<img src="${url}" width="${width}" />`);
      image = editor.locator(".communityMarkdown img");
      d = await proportional(image);
      assert.equal(d.width, "");
      await write();
    }
    // Multiple block images, list/blockquote/table contexts share the same renderer.
    const body = `# 不同宽度\n\n<img src="${url}" alt="半宽图片" width="50%" />\n<img src="${url}" alt="固定宽图片" width="300px" />\n\n- 列表 <img src="${url}" alt="列表图片" width="25%" />\n\n> <img src="${url}" alt="引用图片" width="100" />\n\n| 图片 | 说明 |\n| --- | --- |\n| <img src="${url}" alt="表格图片" width="80" /> | 示例 |`;
    await show(body);
    assert.equal(await editor.locator(".communityMarkdown img").count(), 5);
    assert.equal(await editor.locator(".communityMarkdown li img").count(), 1);
    assert.equal(await editor.locator(".communityMarkdown blockquote img").count(), 1);
    assert.equal(await editor.locator(".communityMarkdown td img").count(), 1);
    await editor.getByRole("button", { name: "保存私密草稿", exact: true }).click();
    await alice
      .locator(".communityReaderHead")
      .getByRole("heading", { name: "HTML 图片宽度验收", exact: true })
      .waitFor();
    let mine = await json(alice, "/posts?mode=mine"),
      post = mine.items.find((p) => p.title === "HTML 图片宽度验收");
    assert(post);
    assert.equal(await alice.locator(".ant-drawer-open .communityMarkdown img").count(), 5);
    assert.equal((await api(bob, url.replace("/api", ""))).status(), 404);
    post = await json(alice, "/posts/" + post.id);
    post = await json(alice, "/posts/" + post.id, "PUT", {
      title: post.title,
      body: post.body,
      tags: post.tags,
      visibility: "PUBLIC",
      publicConsent: true,
      revision: post.revision,
    });
    await bob.goto(base + "/community?tab=latest&post=" + post.id);
    image = bob.locator('.ant-drawer-open .communityMarkdown img[alt="半宽图片"]');
    d = await proportional(image);
    assert(Math.abs(d.w / d.parent - 0.5) < 0.01);
    await bob.reload();
    image = bob.locator('.ant-drawer-open .communityMarkdown img[alt="固定宽图片"]');
    await image.waitFor();
    d = await proportional(image);
    assert(Math.abs(d.w - 300) < 0.5);
    // Admin preview uses the same support; another author cannot attach the image.
    await admin.goto(base + "/admin/community");
    await admin
      .getByRole("row")
      .filter({ hasText: post.title })
      .getByRole("button", { name: /查\s*看/ })
      .click();
    await admin.locator(".ant-drawer-open .communityMarkdown img").first().waitFor();
    assert.equal(await admin.locator(".ant-drawer-open .communityMarkdown img").count(), 5);
    assert.equal(
      (
        await api(
          bob,
          "/posts",
          "POST",
          {
            title: "不能借用别人的HTML图片",
            body: `<img src="${url}" width="50%" />`,
            tags: [],
            visibility: "PUBLIC",
            publicConsent: true,
          },
          { "Idempotency-Key": crypto.randomUUID() },
        )
      ).status(),
      400,
    );
    await json(alice, "/posts/" + post.id + "/withdraw", "POST", { revision: post.revision });
    assert.equal((await api(bob, url.replace("/api", ""))).status(), 404);
    assert.equal((await api(bob, "/posts/" + post.id)).status(), 404);
    assert.equal((await api(admin, url.replace("/api", ""))).status(), 404);
    assert.deepEqual(errors, []);
    assert.deepEqual(external, []);
    fs.writeFileSync(
      path.join(temp, "browser-result.json"),
      JSON.stringify({
        percentAndPixelWidths: true,
        proportionalAndMaxContainerDesktopMobile390: true,
        inlineUppercaseSingleQuoteAndUnquotedWidth: true,
        multipleImagesListQuoteTable: true,
        invalidWidthsIgnored: true,
        scriptStyleHandlersSrcsetAndExternalRequestsBlocked: true,
        markdownAndCodeUnchanged: true,
        privateDraftPublicReaderReloadAdminPreview: true,
        existingAttachmentOwnershipAndWithdrawPermissions: true,
        pageErrors: errors,
      }),
    );
    console.log(
      "PASS HTML image width: percentage/pixels, preview/read/admin/mobile, restricted attributes and unchanged permissions",
    );
  } catch (e) {
    for (const [name, p] of [
      ["alice", alice],
      ["bob", bob],
      ["admin", admin],
    ])
      if (p) {
        console.error(
          "Failure surface:",
          name,
          p.url(),
          await p.locator(".ant-alert").allTextContents(),
          await p
            .locator(".communityMarkdown img")
            .evaluateAll((images) =>
              images.map((i) => ({ alt: i.alt, src: i.getAttribute("src") })),
            ),
        );
        await p
          .screenshot({
            path: path.join(root, ".run/html-image-failure-" + name + ".png"),
            fullPage: true,
            animations: "disabled",
          })
          .catch(() => {});
      }
    throw e;
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e.stack || e.message);
  process.exitCode = 1;
});
