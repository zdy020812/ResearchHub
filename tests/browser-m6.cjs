const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  base = process.env.M6_FRONTEND,
  backend = process.env.M6_BACKEND,
  temp = process.env.M6_TEMP;
if (!backend || !temp) throw new Error("Run tests/m6_acceptance.py");
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
async function until(fn) {
  for (let i = 0; i < 150; i++) {
    if (await fn()) return;
    await sleep(150);
  }
  throw new Error("Acceptance condition timed out");
}
(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true }),
    errors = [],
    externalImages = [];
  let alice, bob, admin;
  try {
    async function page() {
      const p = await browser.newPage({
        viewport: { width: 1450, height: 1050 },
        timezoneId: "America/Los_Angeles",
        permissions: ["geolocation"],
        geolocation: { latitude: 31.2304, longitude: 121.4737, accuracy: 20 },
      });
      p.on("pageerror", (e) => errors.push(e.message));
      p.on("request", (r) => {
        if (r.resourceType() === "image" && r.url().startsWith("https://example.org"))
          externalImages.push(r.url());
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
      const cookies = await p.context().cookies(),
        csrf = cookies.find((c) => c.name === "rh_csrf")?.value;
      return p.request.fetch(backend + "/api" + url, {
        method,
        headers: { Origin: base, "X-CSRF-Token": csrf, ...headers },
        ...(data !== undefined ? { data } : {}),
      });
    }
    async function get(p, url) {
      const r = await api(p, url);
      assert.equal(r.status(), 200, await r.text());
      return r.json();
    }
    async function refresh(p) {
      await p.getByRole("button", { name: "刷新", exact: true }).click();
    }
    async function control(command) {
      fs.writeFileSync(path.join(temp, command + ".request"), "run");
      await until(() => fs.existsSync(path.join(temp, command + ".done")));
    }
    async function closeReader(p) {
      await p.locator(".ant-drawer .ant-drawer-close").click();
      await p.locator(".ant-drawer-open").waitFor({ state: "hidden" });
    }
    alice = await page();
    bob = await page();
    admin = await page();
    await login(alice, process.env.M6_ALICE);
    await login(bob, process.env.M6_BOB);
    await login(admin, process.env.M6_ADMIN);
    const aliceId = (await get(alice, "/me")).id,
      bobId = (await get(bob, "/me")).id;
    const users = (await get(admin, "/admin/users?size=50")).items,
      charlie = users.find((u) => u.email === process.env.M6_CHARLIE);
    assert(charlie);
    assert.equal((await api(alice, `/users/${charlie.id}/follow`, "PUT")).status(), 200);
    assert.equal((await api(bob, `/users/${charlie.id}/follow`, "PUT")).status(), 200);
    await alice.goto(base + "/community");
    await alice.getByRole("heading", { name: "经验社区", exact: true }).waitFor();
    await alice.getByRole("button", { name: "写笔记", exact: true }).click();
    let editor = alice.getByRole("dialog", { name: "写一篇科研笔记", exact: true });
    await editor.getByLabel("笔记标题", { exact: true }).fill("只有我可见的实验草稿");
    await editor
      .getByLabel("笔记正文", { exact: true })
      .fill("# 私密实验记录\n\n正文不会自动进入公开社区。");
    await editor.getByRole("button", { name: "保存私密草稿", exact: true }).click();
    await alice
      .locator(".communityReaderHead")
      .getByRole("heading", { name: "只有我可见的实验草稿" })
      .waitFor();
    let mine = await get(alice, "/posts?mode=mine"),
      draft = mine.items.find((p) => p.title === "只有我可见的实验草稿");
    assert(draft);
    assert.equal((await api(bob, "/posts/" + draft.id)).status(), 404);
    assert.equal((await api(admin, "/admin/posts/" + draft.id)).status(), 404);
    assert.equal((await get(admin, "/admin/posts")).total, 0);
    await closeReader(alice);
    await alice.getByRole("button", { name: "写笔记", exact: true }).click();
    editor = alice.getByRole("dialog", { name: "写一篇科研笔记", exact: true });
    await editor.getByLabel("笔记标题", { exact: true }).fill("训练环境排障：让一次复现更可靠");
    const body =
      '# 从问题到可复现的解决方法\n\n训练任务启动后，先检查依赖版本和设备状态，再保存最小复现脚本。\n\n## 排查步骤\n\n1. 记录环境与报错\n2. 在独立环境验证修复\n3. 保留实验参数与结果\n\n| 检查项 | 处理方式 |\n| --- | --- |\n| 环境依赖 | 固定版本 |\n| 显存占用 | 核验实际进程 |\n\n```python\nprint("reproduce first")\n```\n\n![外部图片](https://example.org/do-not-request.png)\n\n<script>window.communityUnsafe=true</script>';
    await editor.getByLabel("笔记正文", { exact: true }).fill(body);
    await editor.getByLabel("笔记正文", { exact: true }).fill(body + "\n\n上传前补充的实验说明");
    await editor.getByLabel("笔记正文", { exact: true }).evaluate((e) => {
      e.focus();
      e.setSelectionRange(e.value.length, e.value.length);
    });
    await alice.route("**/api/community/images", async (route) => {
      await sleep(1000);
      await route.continue();
    });
    const imageResponse = alice.waitForResponse(
      (r) => r.url().endsWith("/api/community/images") && r.request().method() === "POST",
    );
    await editor
      .locator("input[type=file]")
      .setInputFiles(path.join(root, "docs/images/m5-gpus-desktop.png"));
    await alice
      .getByRole("dialog", { name: "编辑笔记图片", exact: true })
      .getByRole("button", { name: "确认并上传", exact: true })
      .click();
    const imageUploaded = await imageResponse;
    assert.equal(imageUploaded.status(), 201, await imageUploaded.text());
    await alice
      .getByRole("dialog", { name: "编辑笔记图片", exact: true })
      .waitFor({ state: "hidden" });
    await until(async () =>
      (await editor.getByLabel("笔记正文", { exact: true }).inputValue()).includes(
        "/api/community/images/",
      ),
    );
    assert(
      (await editor.getByLabel("笔记正文", { exact: true }).inputValue()).includes(
        "上传前补充的实验说明",
      ),
    );
    await alice.unroute("**/api/community/images");
    await editor.getByRole("tab", { name: /预览/ }).click();
    await editor.locator(".communityMarkdown table").waitFor();
    await editor.locator(".communityMarkdown img").waitFor();
    assert.equal(await alice.evaluate(() => window.communityUnsafe), undefined);
    assert.deepEqual(externalImages, []);
    await editor.getByText("所有已登录成员（公开笔记）", { exact: true }).click();
    await editor.getByRole("button", { name: "发布笔记", exact: true }).click();
    let publish = alice.getByRole("dialog", { name: "确认公开发布" });
    await publish.getByRole("button", { name: "确认发布" }).click();
    await publish.getByText("请先在编辑器中勾选内容共享确认。", { exact: true }).waitFor();
    assert.equal((await get(alice, "/posts?mode=mine")).items.length, 1);
    await publish.getByRole("button", { name: "继续编辑" }).click();
    await editor.getByRole("checkbox", { name: "我确认正文和图片可向所有已登录成员公开" }).check();
    await editor.getByRole("button", { name: "发布笔记", exact: true }).click();
    await alice
      .getByRole("dialog", { name: "确认公开发布" })
      .getByRole("button", { name: "确认发布" })
      .click();
    await alice
      .locator(".communityReaderHead")
      .getByRole("heading", { name: "训练环境排障：让一次复现更可靠" })
      .waitFor();
    mine = await get(alice, "/posts?mode=mine");
    const post = mine.items.find((p) => p.visibility === "PUBLIC");
    assert(post);
    const detail = await get(alice, "/posts/" + post.id),
      image = detail.body.match(/\/api\/community\/images\/[a-f0-9-]{36}/)[0];
    await bob.goto(base + "/community");
    let card = bob.locator(".communityPostCard").filter({ hasText: post.title });
    await card.getByRole("button", { name: post.title, exact: true }).waitFor();
    await card.getByRole("button", { name: /^关\s*注$/ }).click();
    await card.getByRole("button", { name: "已关注", exact: true }).waitFor();
    await card.getByRole("button", { name: "点赞 0", exact: true }).click();
    await card.getByRole("button", { name: "点赞 1", exact: true }).waitFor();
    await card.getByRole("button", { name: "收藏 0", exact: true }).click();
    await card.getByRole("button", { name: "收藏 1", exact: true }).waitFor();
    await card.getByRole("button", { name: post.title, exact: true }).click();
    await bob
      .getByLabel("评论内容", { exact: true })
      .fill("最小复现脚本很有帮助，我也会记录驱动和依赖版本。");
    await bob.getByRole("button", { name: "发表评论", exact: true }).click();
    await bob
      .locator(".communityComment")
      .getByText("最小复现脚本很有帮助，我也会记录驱动和依赖版本。", { exact: true })
      .waitFor();
    await closeReader(bob);
    await bob.getByRole("tab", { name: "关注动态", exact: true }).click();
    await bob.locator(".communityPostCard").filter({ hasText: post.title }).waitFor();
    await bob.getByRole("tab", { name: "我的收藏", exact: true }).click();
    await bob.locator(".communityPostCard").filter({ hasText: post.title }).waitFor();
    await bob.getByRole("tab", { name: "近7天热榜", exact: true }).click();
    await bob
      .getByText("热度 = 点赞 × 2 + 收藏 × 3 + 有效评论数。撤回或下架的笔记不参与排名。", {
        exact: true,
      })
      .waitFor();
    card = bob.locator(".communityPostCard").filter({ hasText: post.title });
    await card
      .locator(".communityAuthor")
      .getByRole("button", { name: /研究员 Alice/ })
      .click();
    let profile = bob.getByRole("dialog", { name: "社区成员", exact: true });
    await profile.getByRole("heading", { name: "研究员 Alice", exact: true }).waitFor();
    await profile.getByRole("button", { name: "研究员 Charlie", exact: true }).waitFor();
    await profile.locator(".ant-modal-close").click();
    await bob.getByRole("button", { name: "签到", exact: true }).click();
    const punch = bob.getByRole("dialog", { name: "确认签到", exact: true });
    await punch.getByText("已记录定位", { exact: true }).waitFor();
    await punch
      .getByRole("checkbox", { name: "我同意记录此次定位或定位失败原因，供本人及管理员查看" })
      .check();
    await punch.getByRole("button", { name: "确认签到", exact: true }).click();
    await punch.waitFor({ state: "hidden" });
    await bob.getByRole("button", { name: "签退", exact: true }).waitFor();
    assert.equal((await get(bob, "/checkins")).streak, 1);
    await refresh(bob);
    await bob.getByRole("button", { name: "签退", exact: true }).waitFor();
    // Expected write failure rolls the optimistic state back; the SQL fact never changes.
    await bob.route("**/api/posts/" + post.id + "/like", async (route) => {
      if (route.request().method() === "DELETE")
        return route.fulfill({
          status: 503,
          contentType: "application/json",
          body: JSON.stringify({ message: "验收用临时失败" }),
        });
      return route.fallback();
    });
    await card.getByRole("button", { name: "点赞 1", exact: true }).click();
    await until(
      async () => !(await card.getByRole("button", { name: "点赞 1", exact: true }).isDisabled()),
    );
    assert.equal((await get(bob, "/posts/" + post.id)).liked, true);
    await bob.unroute("**/api/posts/" + post.id + "/like");
    await bob.getByRole("tab", { name: "最新笔记", exact: true }).click();
    await bob.locator(".communityPostCard").filter({ hasText: post.title }).waitFor();
    await bob.locator(".ant-message-notice").last().waitFor({ state: "hidden" });
    await bob.screenshot({
      path: path.join(root, "docs/images/m6-community-desktop.png"),
      fullPage: true,
      animations: "disabled",
    });
    await bob.setViewportSize({ width: 390, height: 844 });
    await bob.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await bob.screenshot({
      path: path.join(root, "docs/images/m6-community-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    await bob.setViewportSize({ width: 1450, height: 1050 });
    await admin.goto(base + "/admin/community");
    let row = admin.getByRole("row").filter({ hasText: post.title });
    await row.getByRole("button", { name: /^下\s*架$/ }).click();
    let moderation = admin.getByRole("dialog", { name: "下架这篇公开笔记？" });
    assert.equal(await moderation.getByRole("button", { name: "确认下架" }).isDisabled(), true);
    await moderation
      .getByLabel("社区处理原因", { exact: true })
      .fill("示例验收：补充必要来源后再恢复");
    await moderation.getByRole("button", { name: "确认下架" }).click();
    await row.getByText("已下架", { exact: true }).waitFor();
    assert.equal((await api(bob, "/posts/" + post.id)).status(), 404);
    assert.equal((await api(bob, image.replace("/api", ""))).status(), 404);
    await refresh(bob);
    await bob.getByText("暂时没有符合条件的笔记", { exact: true }).waitFor();
    assert.equal((await get(alice, "/posts/" + post.id)).hidden, true);
    await row.getByRole("button", { name: "恢复公开", exact: true }).click();
    moderation = admin.getByRole("dialog", { name: "恢复这篇公开笔记？" });
    await moderation.getByLabel("社区处理原因", { exact: true }).fill("示例验收：来源已补充完整");
    await moderation.getByRole("button", { name: "确认恢复" }).click();
    await row.getByText("公开中", { exact: true }).waitFor();
    await row.getByRole("button", { name: /查\s*看/, exact: true }).click();
    await admin
      .locator(".ant-drawer")
      .getByText("示例验收：补充必要来源后再恢复", { exact: true })
      .waitFor();
    await admin
      .locator(".ant-drawer")
      .getByText("示例验收：来源已补充完整", { exact: true })
      .waitFor();
    await closeReader(admin);
    await control("restart");
    assert.equal((await get(bob, "/posts/" + post.id)).likes, 1);
    assert.equal((await get(bob, "/checkins")).signedToday, true);
    assert.equal((await get(bob, "/feed")).items.length, 1);
    await admin.goto(base + "/admin/statistics");
    await admin.getByRole("heading", { name: "平台统计", exact: true }).waitFor();
    await admin.locator(".communityStatCards").getByText("公开笔记", { exact: true }).waitFor();
    const stats = await get(admin, "/admin/statistics");
    assert.equal(stats.totals.publicPosts, 1);
    assert.equal(stats.totals.likes, 1);
    assert.equal(stats.totals.comments, 1);
    assert.equal(stats.visitors.value, 2);
    assert.equal(stats.visitors.approximate, true);
    await admin.screenshot({
      path: path.join(root, "docs/images/m6-statistics-desktop.png"),
      fullPage: true,
      animations: "disabled",
    });
    await admin.setViewportSize({ width: 390, height: 844 });
    await admin.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
    await admin.waitForFunction(
      () =>
        document.querySelector(".communityChart svg")?.viewBox.baseVal.width === 360 &&
        document.querySelector(".communityChart").scrollWidth <=
          document.querySelector(".communityChart").clientWidth,
    );
    await admin.screenshot({
      path: path.join(root, "docs/images/m6-statistics-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    await admin.setViewportSize({ width: 1450, height: 1050 });
    await alice.goto(base + "/community?tab=mine&post=" + post.id);
    await alice.getByRole("button", { name: "撤回公开", exact: true }).click();
    await alice
      .getByRole("dialog", { name: "撤回这篇公开笔记？" })
      .getByRole("button", { name: /确\s*认/, exact: true })
      .click();
    await alice.locator(".communityReaderHead").getByText("私密草稿", { exact: true }).waitFor();
    assert.equal((await api(bob, "/posts/" + post.id)).status(), 404);
    assert.equal((await api(admin, "/admin/posts/" + post.id)).status(), 404);
    assert.equal((await get(bob, "/feed")).items.length, 0);
    assert.equal((await get(bob, "/posts?mode=favorites")).items.length, 0);
    assert.equal((await get(bob, "/posts?mode=hot")).items.length, 0);
    assert.equal((await api(bob, image.replace("/api", ""))).status(), 404);
    assert.equal((await api(bob, "/admin/statistics")).status(), 403);
    assert.equal((await get(admin, "/admin/statistics")).totals.publicPosts, 0);
    // A same-second feed uses publication sequence, not offsets; new arrivals do not repeat prior pages.
    for (let n = 0; n < 15; n++) {
      const r = await api(
        alice,
        "/posts",
        "POST",
        {
          title: "稳定分页笔记 " + n,
          body: "科研方法记录 " + n,
          visibility: "PUBLIC",
          publicConsent: true,
          tags: ["验收"],
        },
        { "Idempotency-Key": crypto.randomUUID() },
      );
      assert.equal(r.status(), 201);
    }
    await bob.goto(base + "/community?tab=following");
    await until(async () => (await bob.locator(".communityPostCard").count()) === 12);
    await bob.getByRole("button", { name: "加载更多", exact: true }).click();
    await until(async () => (await bob.locator(".communityPostCard").count()) === 15);
    assert.equal(new Set(await bob.locator(".communityPostTitle").allTextContents()).size, 15);
    assert.deepEqual(errors, []);
    assert.deepEqual(externalImages, []);
    fs.writeFileSync(
      path.join(temp, "browser-result.json"),
      JSON.stringify({
        twoMemberEndToEnd: true,
        privateDraftAndAdminIsolation: true,
        explicitPublicConsent: true,
        markdownTableCodeAndUploadedImage: true,
        uploadPreservesDraft: true,
        noExternalImageFetchOrHtmlExecution: true,
        likeFavoriteCommentFollow: true,
        optimisticFailureRollback: true,
        commonFollows: true,
        stableFeedPagination: true,
        dailyCheckin: true,
        moderationAndAudit: true,
        withdrawFiltersFeedFavoritesHotAndImages: true,
        restartPersistence: true,
        hllStatistics: true,
        desktopAndMobile390: true,
        pacificBrowserTimezone: true,
        pageErrors: errors,
      }),
    );
    console.log(
      "PASS Chrome M6: private/public notes, interactions, common follows, stable feed, checkin, moderation, revocation, persistence, HLL and mobile",
    );
  } catch (e) {
    for (const [name, p] of [
      ["alice", alice],
      ["bob", bob],
      ["admin", admin],
    ])
      if (p)
        await p
          .screenshot({
            path: path.join(root, ".run", "m6-failure-" + name + ".png"),
            fullPage: true,
          })
          .catch(() => {});
    throw e;
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e.stack || e.message);
  process.exitCode = 1;
});
