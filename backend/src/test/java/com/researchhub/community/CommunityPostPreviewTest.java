package com.researchhub.community;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** 针对列表摘要的独立测试，覆盖真实 Markdown 结构和受控图片来源。 */
class CommunityPostPreviewTest {

  private static String image(int n) {
    return "/api/community/images/00000000-0000-4000-8000-00000000000" + n;
  }

  @Test
  void htmlImageAndTextProduceReadablePreview() {
    var preview = CommunityPostPreview.from(
      "您好！ <img src=\"" + image(1) + "\" width=\"30%\" />"
    );
    assertEquals("您好！", preview.excerpt());
    assertEquals(
      List.of(new CommunityPostPreview.Thumbnail(image(1), "笔记图片")),
      preview.images()
    );
    assertFalse(preview.hasCode());
  }

  @Test
  void fullBodyParsedBeforeTruncationAndImagesDeduplicatedInOrder() {
    String body =
      "长".repeat(241) +
      "\n\n" +
      "![第一张](" +
      image(1) +
      ")\n\n" +
      "<IMG WIDTH='30%' SRC='" +
      image(2) +
      "' alt='第二张'/>\n\n" +
      "![重复](" +
      image(1) +
      ")\n\n" +
      "![第三张][ref]\n\n[ref]: " +
      image(3) +
      "\n\n" +
      "<img src='" +
      image(4) +
      "' />";
    var preview = CommunityPostPreview.from(body);
    assertEquals("长".repeat(240) + "…", preview.excerpt());
    assertEquals(4, preview.imageCount());
    assertEquals(
      List.of(image(1), image(2), image(3)),
      preview.images().stream().map(CommunityPostPreview.Thumbnail::src).toList()
    );
  }

  @Test
  void markdownFormattingCodeAndTableDoNotLeakMarkup() {
    var preview = CommunityPostPreview.from(
      """
      ## 实验总结
      **粗体**、~~废弃~~、`API` 和 [链接](https://example.org)

      - 条目一
      - 条目二

      ```html
      <img src="%s" />
      secret_example()
      ```

      | 指标 | 数值 |
      | --- | --- |
      | Accuracy | 97 |

      结论
      """.formatted(image(1))
    );
    assertEquals("实验总结 粗体、废弃、API 和 链接 条目一 条目二 结论", preview.excerpt());
    assertTrue(preview.hasCode());
    assertTrue(preview.hasTable());
    assertEquals(0, preview.imageCount());
  }

  @Test
  void externalImagesAndFakeAttributesNeverBecomeThumbnail() {
    var preview = CommunityPostPreview.from(
      """
      <img alt="src='%s'" src="https://example.org/leak" />

      <img data-src="%s" onerror="window.test=1" />

      <script><img src="%s"></script>

      ![外链](https://example.org/x)

      <img src='%s' alt='真实' srcset='https://example.org/x 2x' />
      """.formatted(image(1), image(2), image(3), image(4))
    );
    assertEquals(List.of(new CommunityPostPreview.Thumbnail(image(4), "真实")), preview.images());
    assertEquals(1, preview.imageCount());
    assertEquals("", preview.excerpt());
  }

  @Test
  void tableImagesPreservedAndEmojiNotSplit() {
    var preview = CommunityPostPreview.from(
      "🍂".repeat(241) + "\n\n| 图片 |\n| --- |\n| ![示例](" + image(1) + ") |"
    );
    assertTrue(preview.hasTable());
    assertEquals("🍂".repeat(240) + "…", preview.excerpt());
    assertEquals(image(1), preview.images().get(0).src());
  }
}
