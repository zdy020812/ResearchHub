/** 验证社区卡片摘要、缩略图、内容提示及详情/附件权限。仅使用独立测试账号。 */
const { chromium } = require("../frontend/node_modules/playwright");
const { expect } = require("../frontend/node_modules/playwright/test");
const fs = require("node:fs");
const path = require("node:path");

(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true });
  const base = process.env.M6_FRONTEND;
  const backend = process.env.M6_BACKEND;
  const external = [];
  const imageFile = fs.readFileSync(path.join(__dirname, "../docs/images/m5-gpus-desktop.png"));
  try {
    async function login(email) {
      const page = await browser.newPage({ viewport: { width: 1450, height: 1100 } });
      page.on("request", (request) => {
        if (new URL(request.url()).origin === "https://example.org") external.push(request.url());
      });
      await page.goto(base + "/login");
      await page.getByPlaceholder("name@lab.edu").fill(email);
      await page.getByPlaceholder("请输入密码", { exact: true }).fill(process.env.M6_PASSWORD);
      await page.getByRole("button", { name: "进入工作台" }).click();
      await page.waitForURL("**/dashboard");
      return page;
    }
    async function headers(page) {
      const csrf = (await page.context().cookies()).find((c) => c.name === "rh_csrf").value;
      return { Origin: base, "X-CSRF-Token": csrf };
    }
    async function api(page, url, method = "GET", data) {
      const response = await page.request.fetch(backend + "/api" + url, {
        method,
        headers: { ...(await headers(page)), "Idempotency-Key": crypto.randomUUID() },
        ...(data === undefined ? {} : { data }),
      });
      return response;
    }
    async function json(page, ...args) {
      const response = await api(page, ...args);
      expect(response.ok(), await response.text()).toBeTruthy();
      return response.json();
    }
    async function upload(page) {
      const response = await page.request.post(backend + "/api/community/images", {
        headers: await headers(page),
        multipart: {
          file: { name: "preview.png", mimeType: "image/png", buffer: imageFile },
        },
      });
      expect(response.status()).toBe(201);
      return (await response.json()).url;
    }
    const alice = await login(process.env.M6_ALICE);
    const bob = await login(process.env.M6_BOB);
    const single = await upload(alice);
    const urls = [];
    for (let i = 0; i < 4; i++) urls.push(await upload(alice));

    const first = await json(alice, "/posts", "POST", {
      title: "图文列表示例",
      body: `您好！ <img src="${single}" width="30%" alt="秋景" />`,
      tags: [],
      visibility: "PUBLIC",
      publicConsent: true,
    });
    const mixedBody = [
      "## 实验总结",
      "**实际文字**与 [文献链接](https://example.org/paper)",
      "长".repeat(300),
      ...urls.map((url, index) =>
        index % 2 === 0 ? `![截图${index + 1}](${url})` : `<img src="${url}" width="25%" />`,
      ),
      "![外链](https://example.org/leak.png)",
      "```js\nconst secretExample = 42;\n```",
      "| 指标 | 数值 |\n| --- | --- |\n| Accuracy | 97 |",
    ].join("\n\n");
    const mixed = await json(alice, "/posts", "POST", {
      title: "代码表格与多图列表示例",
      body: mixedBody,
      tags: [],
      visibility: "PUBLIC",
      publicConsent: true,
    });
    const payload = await json(bob, "/posts?mode=latest&size=12");
    const summary = payload.items.find((p) => p.id === mixed.id);
    expect(summary.body).toBeUndefined();
    expect(summary.previewImages.map((image) => image.src)).toEqual(urls.slice(0, 3));
    expect(summary.previewImageCount).toBe(4);
    expect(summary.hasCode).toBeTruthy();
    expect(summary.hasTable).toBeTruthy();

    await bob.goto(base + "/community");
    const card = (title) =>
      bob
        .locator(".communityPostCard")
        .filter({ has: bob.getByRole("button", { name: title, exact: true }) });
    const photo = card(first.title);
    await expect(photo.locator(".communityExcerpt")).toHaveText("您好！");
    const singleImg = photo.locator(".communityPreviewImage img");
    await expect(singleImg).toBeVisible();
    await singleImg.evaluate((image) => image.decode());
    // 单图缩略图须等比例，点击整块内容后仍使用原有 30% 宽度的图片渲染。
    const dimensions = await singleImg.evaluate((i) => ({
      actual: i.clientWidth / i.clientHeight,
      native: i.naturalWidth / i.naturalHeight,
    }));
    expect(Math.abs(dimensions.actual - dimensions.native)).toBeLessThan(0.04);
    await photo.getByRole("button", { name: "查看笔记正文：图文列表示例" }).click();
    const reader = bob.locator(".ant-drawer-open .communityMarkdown");
    await expect(reader.locator("img")).toBeVisible();
    expect(await reader.locator("img").evaluate((i) => i.style.width)).toBe("30%");
    await bob.locator(".ant-drawer-open .ant-drawer-close").click();
    const multi = card(mixed.title);
    await expect(multi.locator(".communityPreviewImage img")).toHaveCount(3);
    await expect(multi.locator(".communityPreviewMore")).toHaveText("+1");
    await expect(multi.getByText("包含代码示例")).toBeVisible();
    await expect(multi.getByText("包含数据表格")).toBeVisible();
    await expect(multi.locator(".communityExcerpt")).not.toContainText("secretExample");
    await expect(multi.locator(".communityExcerpt")).not.toContainText("<img");
    await bob.setViewportSize({ width: 390, height: 844 });
    const geometry = await multi.locator(".communityPreviewImages").evaluate((el) => ({
      image: el.getBoundingClientRect().right,
      card: el.closest(".communityPostCard").getBoundingClientRect().right,
    }));
    expect(geometry.image).toBeLessThanOrEqual(geometry.card);
    await multi.getByRole("button", { name: "查看笔记正文：代码表格与多图列表示例" }).click();
    await expect(reader.locator("img")).toHaveCount(4);
    await expect(reader.locator("pre")).toContainText("secretExample");
    await expect(reader.locator("table")).toContainText("Accuracy");
    expect(external).toEqual([]);
    // 撤回公开后，列表及原图片路径都要重新按权限判断。
    await json(alice, "/posts/" + mixed.id + "/withdraw", "POST", { revision: mixed.revision });
    expect((await api(bob, urls[0].replace("/api", ""))).status()).toBe(404);
    await bob.goto(base + "/community");
    await expect(photo).toBeVisible();
    await expect(multi).toHaveCount(0);
    fs.writeFileSync(
      path.join(process.env.M6_TEMP, "browser-result.json"),
      JSON.stringify({
        readableSummary: true,
        maximumThreeImages: true,
        codeAndTableHints: true,
        originalDrawer: true,
        mobileWidth: true,
        noExternalRequests: true,
        withdrawPermission: true,
      }),
    );
    console.log("PASS 社区列表纯文本、缩略图、代码表格提示、手机布局及权限");
  } finally {
    await browser.close();
  }
})().catch((error) => {
  console.error(error);
  process.exit(1);
});
