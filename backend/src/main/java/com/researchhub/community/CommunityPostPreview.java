package com.researchhub.community;

import java.util.*;
import java.util.regex.Pattern;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.ext.gfm.tables.TableBlock;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.*;
import org.commonmark.parser.Parser;

/**
 * 根据完整 Markdown 生成社区列表摘要。先解析语法树，才能识别代码围栏、表格、图片和链接，
 * 避免在标签中间截断正文，或误把代码里的图片地址当作真正附件。
 */
final class CommunityPostPreview {

  private static final int EXCERPT_LIMIT = 240;
  private static final int IMAGE_LIMIT = 3;
  // CommonMark 的解析器不可变，可以由列表请求共享；每次 parse 都创建独立的语法树。
  private static final Parser PARSER = Parser.builder()
    .extensions(List.of(TablesExtension.create(), StrikethroughExtension.create()))
    .build();
  private static final Pattern IMAGE_TAG = Pattern.compile(
    "<img\\b(?:[^\"'<>]|\"[^\"]*\"|'[^']*')*+>",
    Pattern.CASE_INSENSITIVE
  );
  private static final Pattern ATTRIBUTE = Pattern.compile(
    "\\s+([^\\s\"'<>/=]+)(?:\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'=<>`]+)))?"
  );

  record Thumbnail(String src, String alt) {}

  record Preview(
    String excerpt,
    List<Thumbnail> images,
    int imageCount,
    boolean hasCode,
    boolean hasTable
  ) {}

  private CommunityPostPreview() {}

  /**
   * 列表只返回纯文本、最多三张图片的地址和内容类型提示。完整正文仍由详情接口提供。
   * 使用显式栈按原文顺序遍历节点，代码块和表格的内容不拼接到摘要文字中。
   */
  static Preview from(String markdown) {
    Deque<Node> pending = new ArrayDeque<>();
    pending.push(PARSER.parse(markdown));
    StringBuilder text = new StringBuilder();
    Map<String, Thumbnail> images = new LinkedHashMap<>();
    boolean hasCode = false;
    boolean hasTable = false;

    while (!pending.isEmpty()) {
      Node node = pending.pop();
      if (node instanceof FencedCodeBlock || node instanceof IndentedCodeBlock) {
        hasCode = true;
        text.append(' ');
        continue;
      }
      if (node instanceof TableBlock) {
        hasTable = true;
        // 表格不展示文字行，但其中的真实图片仍可出现在缩略图区。
        collectTableImages(node, images);
        text.append(' ');
        continue;
      }
      if (node instanceof Image image) {
        addImage(images, image.getDestination(), imageAlt(image));
        text.append(' ');
        continue;
      }
      if (node instanceof HtmlInline html) {
        collectHtmlImages(html.getLiteral(), images);
        continue;
      }
      if (node instanceof HtmlBlock html) {
        collectHtmlImages(html.getLiteral(), images);
        text.append(' ');
        continue;
      }
      if (node instanceof Text literal) text.append(literal.getLiteral());
      else if (node instanceof Code code) text.append(code.getLiteral());
      else if (
        node instanceof Block || node instanceof SoftLineBreak || node instanceof HardLineBreak
      ) text.append(' ');

      pushChildren(pending, node);
    }
    String excerpt = text.toString().replaceAll("(?U)\\s+", " ").strip();
    if (excerpt.codePointCount(0, excerpt.length()) > EXCERPT_LIMIT) {
      // 按 Unicode 码点截取，避免把 emoji 的两个 UTF-16 代码单元分开。
      excerpt =
        excerpt.substring(0, excerpt.offsetByCodePoints(0, EXCERPT_LIMIT)).stripTrailing() + "…";
    }
    return new Preview(
      excerpt,
      images.values().stream().limit(IMAGE_LIMIT).toList(),
      images.size(),
      hasCode,
      hasTable
    );
  }

  /** 反向压栈，使遍历顺序与正文从左到右的顺序相同。 */
  private static void pushChildren(Deque<Node> pending, Node node) {
    for (Node child = node.getLastChild(); child != null; child = child.getPrevious()) {
      pending.push(child);
    }
  }

  /** 图片替代文字也来自语法树，去掉 Markdown 格式标记，保留可读名称。 */
  private static String imageAlt(Image image) {
    Deque<Node> pending = new ArrayDeque<>();
    pushChildren(pending, image);
    StringBuilder alt = new StringBuilder();
    while (!pending.isEmpty()) {
      Node node = pending.pop();
      if (node instanceof Text literal) alt.append(literal.getLiteral());
      else if (node instanceof Code code) alt.append(code.getLiteral());
      else if (node instanceof SoftLineBreak || node instanceof HardLineBreak) alt.append(' ');
      pushChildren(pending, node);
    }
    return alt.toString();
  }

  /** 表格单元格可能包含 Markdown 图片或受控 HTML 图片，遍历这些节点以保留真实附件。 */
  private static void collectTableImages(Node table, Map<String, Thumbnail> images) {
    Deque<Node> pending = new ArrayDeque<>();
    pushChildren(pending, table);
    while (!pending.isEmpty()) {
      Node node = pending.pop();
      if (node instanceof Image image) {
        addImage(images, image.getDestination(), imageAlt(image));
      } else if (node instanceof HtmlInline html) {
        collectHtmlImages(html.getLiteral(), images);
      } else pushChildren(pending, node);
    }
  }

  /**
   * 兼容详情中支持的独立/行内 img 标签。只在 HTML 节点完全由 img 和空白组成时提取，
   * 因此 script、iframe、其他 HTML 容器或代码里的字符串都不会产生缩略图。
   */
  private static void collectHtmlImages(String html, Map<String, Thumbnail> images) {
    var matcher = IMAGE_TAG.matcher(html);
    List<Thumbnail> parsed = new ArrayList<>();
    int end = 0;
    while (matcher.find()) {
      if (!html.substring(end, matcher.start()).isBlank()) return;
      var attributes = parseAttributes(matcher.group());
      if (attributes == null) return;
      parsed.add(
        new Thumbnail(attributes.getOrDefault("src", ""), attributes.getOrDefault("alt", ""))
      );
      end = matcher.end();
    }
    if (!html.substring(end).isBlank()) return;
    for (Thumbnail image : parsed) addImage(images, image.src(), image.alt());
  }

  /**
   * 属性按完整词法单元读取，避免把 alt 或事件属性中的 src 字样当作真正地址。
   * 这里只获取 src/alt，宽度、样式、事件以及 srcset 等属性不会返回给列表。
   */
  private static Map<String, String> parseAttributes(String tag) {
    String source = tag.substring(4, tag.length() - 1).replaceFirst("/\\s*$", "");
    var matcher = ATTRIBUTE.matcher(source);
    Map<String, String> attributes = new HashMap<>();
    int start = 0;
    while (start < source.length()) {
      matcher.region(start, source.length());
      if (!matcher.lookingAt()) {
        if (source.substring(start).isBlank()) break;
        return null;
      }
      String name = matcher.group(1).toLowerCase(Locale.ROOT);
      String value = Objects.toString(
        matcher.group(2),
        Objects.toString(matcher.group(3), Objects.toString(matcher.group(4), ""))
      );
      if (name.equals("src") || name.equals("alt")) attributes.putIfAbsent(name, value);
      start = matcher.end();
    }
    return attributes;
  }

  /** 使用已存在的社区内部图片路径规则。图片内容请求仍由 CommunityImages.content 做实时权限校验。 */
  private static void addImage(Map<String, Thumbnail> images, String src, String alt) {
    if (!CommunityService.IMAGE.matcher(src).matches()) return;
    String name = Objects.toString(alt, "").strip();
    if (name.isEmpty()) name = "笔记图片";
    if (name.codePointCount(0, name.length()) > 80) name = name.substring(
      0,
      name.offsetByCodePoints(0, 80)
    );
    images.putIfAbsent(src, new Thumbnail(src, name));
  }
}
