const { chromium } = require("../frontend/node_modules/playwright");
const fs = require("fs"),
  path = require("path"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, ".."),
  base = process.env.M6_FRONTEND,
  temp = process.env.M6_TEMP;
if (!temp) throw new Error("Run with tests/m6_acceptance.py");
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function until(fn) {
  for (let i = 0; i < 120; i++) {
    if (await fn()) return;
    await sleep(100);
  }
  throw new Error("Image editor assertion timed out");
}
(async () => {
  const browser = await chromium.launch({ channel: "chrome", headless: true }),
    page = await browser.newPage({ viewport: { width: 1450, height: 1100 } }),
    errors = [];
  let posts = 0;
  page.on("pageerror", (e) => errors.push(e.message));
  page.on("request", (r) => {
    if (r.method() === "POST" && r.url().endsWith("/api/community/images")) posts++;
  });
  try {
    await page.goto(base + "/login");
    await page.getByPlaceholder("name@lab.edu").fill(process.env.M6_ALICE);
    await page.getByPlaceholder("请输入密码", { exact: true }).fill(process.env.M6_PASSWORD);
    await page.getByRole("button", { name: "进入工作台" }).click();
    await page.waitForURL("**/dashboard");
    await page.goto(base + "/community");
    await page.getByRole("button", { name: "写笔记", exact: true }).click();
    const editor = page.getByRole("dialog", { name: "写一篇科研笔记", exact: true }),
      input = editor.getByLabel("笔记正文", { exact: true }),
      modal = page.getByRole("dialog", { name: "编辑笔记图片", exact: true });
    await editor.getByLabel("笔记标题", { exact: true }).fill("图片编辑验收");
    await input.fill("光标之前\n光标之后");
    async function pick(name) {
      await editor.locator("input[type=file]").setInputFiles(path.join(temp, name));
      await modal.waitFor();
      await modal.getByRole("button", { name: "确认并上传", exact: true }).waitFor();
      await until(
        async () =>
          !(await modal.getByRole("button", { name: "确认并上传", exact: true }).isDisabled()),
      );
    }
    async function size() {
      return modal.getByTestId("image-output-size").textContent();
    }
    async function upload() {
      const response = page.waitForResponse(
        (r) => r.url().endsWith("/api/community/images") && r.request().method() === "POST",
      );
      await modal.getByRole("button", { name: "确认并上传", exact: true }).click();
      const r = await response;
      assert.equal(r.status(), 201, await r.text());
      const { url } = await r.json();
      await modal.waitFor({ state: "hidden" });
      await until(async () => (await input.inputValue()).includes(url));
      return url;
    }
    async function pixels(url) {
      return page.evaluate(async (url) => {
        const image = new Image();
        image.src = url;
        await image.decode();
        const canvas = document.createElement("canvas");
        canvas.width = image.naturalWidth;
        canvas.height = image.naturalHeight;
        const c = canvas.getContext("2d");
        c.drawImage(image, 0, 0);
        return {
          width: canvas.width,
          height: canvas.height,
          colors: [
            [0.2, 0.2],
            [0.8, 0.2],
            [0.2, 0.8],
            [0.8, 0.8],
          ].map(([x, y]) =>
            Array.from(
              c.getImageData(Math.floor(x * canvas.width), Math.floor(y * canvas.height), 1, 1)
                .data,
            ).slice(0, 3),
          ),
        };
      }, url);
    }
    // Local cancel, no multipart request or text mutation. Restore the original caret.
    await input.evaluate((e) => {
      e.focus();
      e.setSelectionRange(5, 5);
    });
    await pick("exif-1.jpg");
    assert.equal(posts, 0);
    await modal.getByRole("button", { name: "取消", exact: true }).click();
    await modal.waitFor({ state: "hidden" });
    assert.equal(posts, 0);
    assert.equal(await input.inputValue(), "光标之前\n光标之后");
    await until(() =>
      input.evaluate((e) => document.activeElement === e && e.selectionStart === 5),
    );
    const color = { R: [255, 0, 0], G: [0, 255, 0], B: [0, 0, 255], Y: [255, 255, 0] },
      expected = ["RGBY", "GRYB", "YBGR", "BYRG", "RBGY", "BRYG", "YGBR", "GYRB"];
    for (let n = 1; n <= 8; n++) {
      const before = posts;
      await input.fill("光标之前\n光标之后");
      await input.evaluate((e) => {
        e.focus();
        e.setSelectionRange(5, 5);
      });
      await pick(`exif-${n}.jpg`);
      assert.equal(posts, before);
      assert.equal(await size(), n < 5 ? "160 × 100 像素" : "100 × 160 像素");
      if (n > 1) await modal.getByText("已自动校正 EXIF 方向", { exact: true }).waitFor();
      if (n === 6) {
        await modal.getByRole("button", { name: "顺时针旋转90度", exact: true }).click();
        await until(async () => (await size()) === "160 × 100 像素");
        await modal.getByRole("button", { name: "逆时针旋转90度", exact: true }).click();
        await until(async () => (await size()) === "100 × 160 像素");
        for (let i = 0; i < 4; i++)
          await modal.getByRole("button", { name: "顺时针旋转90度", exact: true }).click();
        await modal.getByRole("button", { name: "重置图片编辑", exact: true }).click();
      }
      const url = await upload(),
        image = await pixels(url);
      assert.equal(image.width, n < 5 ? 160 : 100);
      assert.equal(image.height, n < 5 ? 100 : 160);
      image.colors.forEach((rgb, i) =>
        rgb.forEach((value, k) =>
          assert(
            Math.abs(value - color[expected[n - 1][i]][k]) < 25,
            `EXIF ${n}, quadrant ${i}: ${rgb}`,
          ),
        ),
      );
      assert.equal(await input.inputValue(), `光标之前\n\n\n![图片](${url})\n\n光标之后`);
      await until(() =>
        input.evaluate(
          (e) => document.activeElement === e && e.selectionStart === e.value.indexOf("光标之后"),
        ),
      );
    }
    // Actual crop, zoom, pan, both rotations, reset, retry, selection replacement.
    await input.fill("前文选中后文");
    await input.evaluate((e) => {
      e.focus();
      e.setSelectionRange(2, 4);
    });
    await pick("wide.png");
    assert.equal(await size(), "2048 × 1280 像素");
    const handle = modal.locator('[data-crop-handle="se"]'),
      b = await handle.boundingBox();
    await page.mouse.move(b.x + b.width / 2, b.y + b.height / 2);
    await page.mouse.down();
    await page.mouse.move(b.x - 130, b.y - 80, { steps: 10 });
    await page.mouse.up();
    assert.notEqual(await size(), "2048 × 1280 像素");
    const cropBefore = await size();
    await modal.getByRole("button", { name: "放大笔记图片", exact: true }).click();
    assert.notEqual(await size(), cropBefore);
    const sampleBefore = await modal
      .getByLabel("编辑结果预览", { exact: true })
      .evaluate((e) => e.toDataURL());
    const stage = modal.getByRole("group", { name: "笔记图片裁剪区域" }),
      s = await stage.boundingBox();
    await page.mouse.move(s.x + s.width / 2, s.y + s.height / 2);
    await page.mouse.down();
    await page.mouse.move(s.x + s.width / 2 + 60, s.y + s.height / 2 + 25, { steps: 10 });
    await page.mouse.up();
    assert.notEqual(
      await modal.getByLabel("编辑结果预览", { exact: true }).evaluate((e) => e.toDataURL()),
      sampleBefore,
    );
    const preserved = await modal
      .getByLabel("编辑结果预览", { exact: true })
      .evaluate((e) => e.toDataURL());
    const preservedSize = await size();
    await modal.getByRole("button", { name: "顺时针旋转90度", exact: true }).click();
    await modal.getByRole("button", { name: "逆时针旋转90度", exact: true }).click();
    await until(async () => (await size()) === preservedSize);
    assert.equal(
      await modal.getByLabel("编辑结果预览", { exact: true }).evaluate((e) => e.toDataURL()),
      preserved,
    );
    await modal.getByRole("button", { name: "重置图片编辑", exact: true }).click();
    await until(async () => (await size()) === "2048 × 1280 像素");
    await modal.getByRole("button", { name: "顺时针旋转90度", exact: true }).click();
    await until(async () => (await size()) === "1280 × 2048 像素");
    await modal.getByRole("button", { name: "逆时针旋转90度", exact: true }).click();
    await until(async () => (await size()) === "2048 × 1280 像素");
    await page.route("**/api/community/images", (route) =>
      route.fulfill({
        status: 503,
        contentType: "application/json",
        body: JSON.stringify({ message: "验收：网络中断，请重试" }),
      }),
    );
    await modal.getByRole("button", { name: "确认并上传", exact: true }).click();
    await modal.getByText("验收：网络中断，请重试", { exact: true }).waitFor();
    assert.equal(await input.inputValue(), "前文选中后文");
    assert.equal(await size(), "2048 × 1280 像素");
    await page.unroute("**/api/community/images");
    const url = await upload();
    assert.equal(await input.inputValue(), `前文\n\n![图片](${url})\n\n后文`);
    await editor.getByRole("tab", { name: /预览/ }).click();
    const image = editor.locator(".communityMarkdown img");
    await image.waitFor();
    await image.evaluate((i) => i.decode());
    async function fits() {
      const dims = await image.evaluate((i) => ({
        w: i.getBoundingClientRect().width,
        h: i.getBoundingClientRect().height,
        parent: i.parentElement.getBoundingClientRect().width,
        nw: i.naturalWidth,
        nh: i.naturalHeight,
      }));
      assert(dims.w <= dims.parent + 0.5);
      assert(Math.abs(dims.w / dims.h - dims.nw / dims.nh) < 0.01);
    }
    await fits();
    await page.setViewportSize({ width: 390, height: 844 });
    await fits();
    await page.screenshot({
      path: path.join(root, "docs/images/community-image-preview-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    await editor.getByRole("tab", { name: /编写 Markdown/ }).click();
    await pick("exif-6.jpg");
    await page.screenshot({
      path: path.join(root, "docs/images/community-image-editor-mobile.png"),
      fullPage: true,
      animations: "disabled",
    });
    assert(await modal.getByRole("button", { name: "确认并上传", exact: true }).isEnabled());
    await modal.getByRole("button", { name: "取消", exact: true }).click();
    await modal.waitFor({ state: "hidden" });
    await page.setViewportSize({ width: 1450, height: 1100 });
    // >5 MiB still allowed; exact 10 MiB accepted and above the limit blocked locally.
    const photo = fs.readFileSync(path.join(temp, "photo-7mb.png"));
    assert(photo.length > 5 * 1024 * 1024 && photo.length < 10 * 1024 * 1024);
    await pick("photo-7mb.png");
    await upload();
    const exact = Buffer.concat([
      fs.readFileSync(path.join(temp, "exif-1.jpg")),
      Buffer.alloc(10 * 1024 * 1024 - fs.statSync(path.join(temp, "exif-1.jpg")).size),
    ]);
    await editor
      .locator("input[type=file]")
      .setInputFiles({ name: "exact.jpg", mimeType: "image/jpeg", buffer: exact });
    await until(
      async () =>
        !(await modal.getByRole("button", { name: "确认并上传", exact: true }).isDisabled()),
    );
    await modal.getByRole("button", { name: "取消", exact: true }).click();
    await modal.waitFor({ state: "hidden" });
    for (const file of [
      {
        name: "above.jpg",
        mimeType: "image/jpeg",
        buffer: Buffer.concat([exact, Buffer.from([1])]),
      },
      { name: "fake.png", mimeType: "image/png", buffer: Buffer.from("not an image") },
      { name: "other.gif", mimeType: "image/gif", buffer: Buffer.from("GIF89a") },
    ]) {
      const before = posts,
        text = await input.inputValue();
      await editor.locator("input[type=file]").setInputFiles(file);
      await modal.getByRole("alert").waitFor();
      assert(await modal.getByRole("button", { name: "确认并上传", exact: true }).isDisabled());
      assert.equal(posts, before);
      assert.equal(await input.inputValue(), text);
      await modal.getByRole("button", { name: "取消", exact: true }).click();
      await modal.waitFor({ state: "hidden" });
    }
    await pick("wide.png");
    await page.screenshot({
      path: path.join(root, "docs/images/community-image-editor-desktop.png"),
      fullPage: true,
      animations: "disabled",
    });
    await modal.getByRole("button", { name: "取消", exact: true }).click();
    assert.deepEqual(errors, []);
    fs.writeFileSync(
      path.join(temp, "browser-result.json"),
      JSON.stringify({
        selectEditsBeforeUpload: true,
        cancelNoRequestOrMutation: true,
        exifEightOrientationsPixelVerified: true,
        clockwiseCounterclockwiseAndReset: true,
        freeCropZoomPan: true,
        canvasExportAnd2048Edge: true,
        caretSelectionAndFocus: true,
        retryPreservesEdits: true,
        proportionalPreviewDesktopAndMobile390: true,
        aboveFiveMiBAccepted: true,
        exactTenMiBAccepted: true,
        aboveTenMiBAndBadFormatsBlocked: true,
        pageErrors: errors,
      }),
    );
    console.log(
      "PASS community image editor: 8 EXIF pixel transforms, crop/zoom/pan/rotate/reset, caret, cancel/retry, 10 MiB and mobile",
    );
  } catch (e) {
    await page
      .screenshot({
        path: path.join(root, ".run/community-image-failure.png"),
        fullPage: true,
        animations: "disabled",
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
