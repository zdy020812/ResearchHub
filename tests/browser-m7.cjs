// Chromium 使用隔离成员登录，直接操作生产构建中的实验和报告页面。
const { chromium } = require("../frontend/node_modules/playwright");
const { expect } = require("../frontend/node_modules/playwright/test");
const fs = require("node:fs");

(async () => {
  const browser = await chromium.launch({
    channel: process.env.BROWSER_CHANNEL || "chrome",
    headless: true,
  });
  try {
    const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
    // 使用与真实用户相同的登录页面建立会话。
    await page.goto(process.env.M7_FRONTEND + "/login");
    await page.getByPlaceholder("name@lab.edu").fill(process.env.M7_EMAIL);
    await page.getByPlaceholder("请输入密码", { exact: true }).fill(process.env.M7_PASSWORD);
    await page.getByRole("button", { name: "进入工作台" }).click();
    await page.waitForURL((url) => !url.pathname.includes("/login"));
    await page.goto(process.env.M7_FRONTEND + "/research");
    await expect(page.getByRole("heading", { name: "实验与报告" })).toBeVisible();
    await page.getByRole("button", { name: "新建实验", exact: true }).click();
    const editor = page.getByRole("dialog", { name: "新建实验" });
    await editor.getByRole("textbox", { name: "实验名称" }).fill("M7 浏览器新建实验");
    await editor.getByRole("button", { name: "保存实验", exact: true }).click();
    await expect(page.getByRole("dialog", { name: "M7 浏览器新建实验" })).toBeVisible();
    await page.locator(".ant-drawer-close").click();
    await page.getByRole("button", { name: "M7 合成基线", exact: true }).click();
    await expect(page.getByRole("img", { name: "Accuracy 指标图" })).toBeVisible();
    await expect(page.getByText("修订 3", { exact: true })).toBeVisible();
    await page.locator(".ant-drawer-close").click();
    const baseRow = page.getByRole("row").filter({ hasText: "M7 合成基线" });
    const candidateRow = page.getByRole("row").filter({ hasText: "M7 合成改进" });
    await baseRow.getByRole("checkbox").check();
    await candidateRow.getByRole("checkbox").check();
    await page.getByRole("button", { name: /对比选中实验/ }).click();
    await expect(page.getByText("基线：M7 合成基线")).toBeVisible();
    await expect(page.getByText("8 个百分点", { exact: true })).toBeVisible();
    await page.getByRole("tab", { name: "科研报告" }).click();
    await page.getByRole("button", { name: "M7 合成实验报告", exact: true }).click();
    await expect(page.getByRole("button", { name: "导出 Markdown" })).toBeEnabled();
    await expect(page.getByText(/已有新修订/)).toBeVisible();
    const download = page.waitForEvent("download");
    await page.getByRole("button", { name: "导出 Markdown" }).click();
    const file = await download;
    expect(file.suggestedFilename()).toBe("M7 合成实验报告.md");
    fs.writeFileSync(
      process.env.M7_RESULT,
      JSON.stringify({
        createExperiment: true,
        chart: true,
        baseline: true,
        reportReview: true,
        markdownDownload: true,
      }),
    );
    console.log("PASS M7 Chromium 实验详情、图表、基线对比、修订提示与真实下载");
  } finally {
    await browser.close();
  }
})().catch((error) => {
  console.error(error);
  process.exit(1);
});
