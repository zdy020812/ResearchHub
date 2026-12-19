// Read-only verification of the user-requested persistent local demo accounts.
const { chromium } = require("../frontend/node_modules/playwright");
const assert = require("assert/strict"),
  fs = require("fs"),
  path = require("path");
const base = "http://127.0.0.1:5174",
  root = path.resolve(__dirname, "..");
(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true }),
    errors = [],
    results = [];
  try {
    for (let n = 1; n <= 3; n++) {
      const page = await browser.newPage({ viewport: { width: 1450, height: 1100 } });
      page.on("pageerror", (e) => errors.push(e.message));
      try {
        await page.goto(base + "/login");
        await page.getByPlaceholder("name@lab.edu").fill(`test${n}@qq.com`);
        await page.getByPlaceholder("请输入密码", { exact: true }).fill(`test${n}`);
        await page.getByRole("button", { name: "进入工作台" }).click();
        await page.waitForURL("**/dashboard");
        await page.goto(base + "/community?tab=mine");
        await page.getByRole("heading", { name: "经验社区", exact: true }).waitFor();
        await page.locator(".communityPostCard").first().waitFor();
        const response = await page.request.get(base + "/api/posts?mode=mine");
        assert.equal(response.status(), 200);
        const mine = await response.json();
        const demo = mine.items.filter((p) => p.tags.includes("演示"));
        assert.equal(demo.length, 12);
        assert(demo.every((p) => p.visibility === "PUBLIC" && p.comments >= 3));
        await page.locator(".communityPostCard").first().locator(".communityPostTitle").click();
        await page.locator(".communityComments").waitFor();
        await page.waitForFunction(
          () => document.querySelectorAll(".communityComment").length >= 3,
        );
        assert((await page.locator(".communityComment").count()) >= 3);
        await page.locator(".ant-drawer-open .ant-drawer-close").click();
        await page.locator(".ant-drawer-open").waitFor({ state: "hidden" });
        await page.getByRole("tab", { name: "关注动态", exact: true }).click();
        await page.locator(".communityPostCard").first().waitFor();
        const following = await (await page.request.get(base + "/api/posts?mode=following")).json();
        assert(following.items.length > 0);
        assert(following.items.every((p) => !p.mine));
        if (n === 1) {
          await page.getByRole("tab", { name: "最新笔记", exact: true }).click();
          await page.locator(".communityPostCard").first().waitFor();
          await page.screenshot({
            path: path.join(root, "docs/images/community-demo-desktop.png"),
            fullPage: true,
            animations: "disabled",
          });
          await page.setViewportSize({ width: 390, height: 844 });
          await page.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth);
          await page.screenshot({
            path: path.join(root, "docs/images/community-demo-mobile.png"),
            fullPage: true,
            animations: "disabled",
          });
          await page.setViewportSize({ width: 1450, height: 1100 });
          const imagePost = demo.find(
            (p) => p.title === "实验能跑起来之后，还应该留下哪些环境信息？",
          );
          assert(imagePost);
          await page.goto(base + "/community?tab=mine&post=" + imagePost.id);
          const image = page.locator(".ant-drawer-open .communityMarkdown img");
          await image.waitFor();
          await image.evaluate((i) => i.decode());
          assert(await image.evaluate((i) => i.naturalWidth > 0));
          await page.locator(".communityComment").nth(2).waitFor();
          await page.screenshot({
            path: path.join(root, "docs/images/community-demo-note.png"),
            fullPage: true,
            animations: "disabled",
          });
        }
        results.push({
          email: `test${n}@qq.com`,
          passwordLogin: true,
          publicNotes: demo.length,
          minimumCommentsPerNote: 3,
          followingFeed: true,
        });
      } finally {
        await page
          .evaluate(async () => {
            const csrf = document.cookie
              .split("; ")
              .find((c) => c.startsWith("rh_csrf="))
              ?.split("=")[1];
            await fetch("/api/auth/logout", { method: "POST", headers: { "X-CSRF-Token": csrf } });
          })
          .catch(() => {});
        await page.context().close();
      }
    }
    assert.deepEqual(errors, []);
    fs.writeFileSync(
      path.join(root, "docs/COMMUNITY_DEMO_BROWSER_RESULTS.json"),
      JSON.stringify(
        {
          accounts: results,
          attachedImageAndDiscussion: true,
          desktopAndMobile390: true,
          pageErrors: errors,
        },
        null,
        2,
      ) + "\n",
    );
    console.log(
      "PASS persistent demo: three password logins, each 12 public notes, discussions, follow feed, image and mobile",
    );
  } finally {
    await browser.close();
  }
})().catch((e) => {
  console.error(e.stack || e.message);
  process.exitCode = 1;
});
