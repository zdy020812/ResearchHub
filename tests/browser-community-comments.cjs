/** 使用隔离测试账号验证纯图片评论、图文回复、预览、删除和权限。 */
const { chromium } = require("../frontend/node_modules/playwright");
const { expect } = require("../frontend/node_modules/playwright/test");
const fs = require("node:fs");
const path = require("node:path");

(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true });
  const base = process.env.M6_FRONTEND;
  const backend = process.env.M6_BACKEND;
  // 真实 PNG 数据，两张文件用于验证选择、移除与多图提交。
  const buffer = fs.readFileSync(path.join(__dirname, "../docs/images/m5-gpus-desktop.png"));
  const photo = (name) => ({ name, mimeType: "image/png", buffer });
  try {
    async function login(email, viewport) {
      const page = await browser.newPage({ viewport });
      page.setDefaultTimeout(10000);
      await page.goto(base + "/login");
      await page.getByPlaceholder("name@lab.edu").fill(email);
      await page.getByPlaceholder("请输入密码", { exact: true }).fill(process.env.M6_PASSWORD);
      await page.getByRole("button", { name: "进入工作台" }).click();
      await page.waitForURL("**/dashboard");
      return page;
    }
    async function request(page, url, method = "GET", data) {
      const csrf = (await page.context().cookies()).find((c) => c.name === "rh_csrf").value;
      return page.request.fetch(backend + "/api" + url, {
        method,
        headers: { Origin: base, "X-CSRF-Token": csrf, "Idempotency-Key": crypto.randomUUID() },
        ...(data === undefined ? {} : { data }),
      });
    }
    async function json(page, ...args) {
      const response = await request(page, ...args);
      expect(response.ok(), await response.text()).toBeTruthy();
      return response.json();
    }
    const alice = await login(process.env.M6_ALICE, { width: 1440, height: 1000 });
    const bob = await login(process.env.M6_BOB, { width: 390, height: 844 });
    const post = await json(alice, "/posts", "POST", {
      title: "讨论图片与指定回复",
      body: "分享科研实验中的发现",
      tags: [],
      visibility: "PUBLIC",
      publicConsent: true,
    });
    const url = base + "/community?tab=latest&post=" + post.id;
    await bob.goto(url);
    const composer = bob.locator(".communityCommentComposer");
    const input = composer.locator('input[type="file"]');
    await expect(composer.getByRole("button", { name: "发表评论" })).toBeDisabled();
    await input.setInputFiles([photo("first.png"), photo("second.png")]);
    await expect(composer.locator(".communityCommentImageDraft")).toHaveCount(2);
    await composer.getByRole("button", { name: "移除图片 1" }).click();
    await expect(composer.locator(".communityCommentImageDraft")).toHaveCount(1);
    await input.setInputFiles(photo("third.png"));
    await expect(composer.locator(".communityCommentImageDraft")).toHaveCount(2);
    await expect(composer.getByRole("button", { name: "发表评论" })).toBeEnabled();
    await composer.getByRole("button", { name: "发表评论" }).click();
    const comments = bob.locator(".communityComment");
    await expect(comments).toHaveCount(1);
    await expect(comments.locator(".communityCommentImages img")).toHaveCount(2);
    await comments
      .locator(".communityCommentImages img")
      .first()
      .evaluate((img) => img.decode());
    const target = (await json(bob, "/posts/" + post.id + "/comments")).items[0];
    expect(target.body).toBe("");
    expect(target.images).toHaveLength(2);
    await comments.locator(".communityCommentImages .ant-image-mask").first().click();
    await expect(bob.locator(".ant-image-preview-img").first()).toBeVisible();
    await bob.keyboard.press("Escape");
    await expect(bob.locator(".ant-image-preview-img").first()).toBeHidden();
    await expect(comments).toHaveCount(1);
    expect(await bob.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);

    await alice.goto(url);
    const aliceComment = alice.locator(".communityComment").first();
    await expect(aliceComment.locator(".communityCommentImages img")).toHaveCount(2);
    await aliceComment.getByRole("button", { name: "回复" }).click();
    const reply = alice.locator(".communityCommentComposer");
    await expect(reply.locator(".communityReplyTarget")).toContainText("研究员 Bob");
    await reply.getByRole("button", { name: "取消回复" }).click();
    await expect(reply.locator(".communityReplyTarget")).toHaveCount(0);
    await aliceComment.getByRole("button", { name: "回复" }).click();
    await reply.getByLabel("评论内容").fill("这是我的补充截图");
    await reply.locator('input[type="file"]').setInputFiles(photo("reply.png"));
    await reply.getByRole("button", { name: "发表回复" }).click();
    const replyCard = alice.locator(".communityComment").filter({ hasText: "这是我的补充截图" });
    await expect(replyCard.locator(".communityCommentReply")).toContainText("研究员 Bob");
    await expect(replyCard.locator("img[alt='评论图片 1']")).toBeVisible();
    const result = (await json(alice, "/posts/" + post.id + "/comments")).items;
    expect(result[1].replyTo.id).toBe(target.id);
    expect(result[1].replyTo.name).toBe("研究员 Bob");
    expect(result[1].images).toHaveLength(1);

    // 删除被回复的评论，原图链接撤销，后续回复仍可阅读并明确显示目标失效。
    await bob.goto(url);
    await expect(bob.locator(".communityComment")).toHaveCount(2);
    await bob
      .locator(".communityComment")
      .first()
      .getByRole("button", { name: /删\s*除/ })
      .click();
    await bob
      .getByRole("dialog", { name: "删除这条评论？" })
      .getByRole("button", { name: /确\s*认/ })
      .click();
    await expect(bob.locator(".communityComment")).toHaveCount(1);
    await expect(bob.locator(".communityCommentReply")).toContainText("已不可用的评论");
    expect((await request(alice, target.images[0].replace("/api", ""))).status()).toBe(404);
    expect((await request(bob, result[1].images[0].replace("/api", ""))).status()).toBe(200);
    console.log("PASS 手机多图纯图片评论、大图预览、指定图文回复、删除图片权限及回复保留");
    fs.writeFileSync(
      path.join(process.env.M6_TEMP, "browser-result.json"),
      JSON.stringify({
        imageComments: true,
        directReplies: true,
        mobile: true,
        deletedImageAccessDenied: true,
      }),
    );
  } finally {
    await browser.close();
  }
})().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
