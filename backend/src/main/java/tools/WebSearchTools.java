package tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 联网工具：网页搜索 + 打开网页读正文。
 *
 * 搜索用必应（cn.bing.com）的网页版，不需要 API Key；
 * 搜索结果只是标题和摘要，想看细节就再用 fetchWebPage 打开具体链接。
 */
@Component
public class WebSearchTools {

    /** 必应不认程序默认的 UA，带个浏览器的 */
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0 Safari/537.36";

    /** 一页正文最多取多少字，太多会挤爆上下文 */
    private static final int MAX_PAGE_CHARS = 6000;
    /** 下载网页时的上限，防止拖一个超大文件 */
    private static final int MAX_PAGE_BYTES = 2 * 1024 * 1024;

    private static final Pattern RESULT_BLOCK = Pattern.compile(
            "<li class=\"b_algo\".*?</li>", Pattern.DOTALL);
    private static final Pattern RESULT_LINK = Pattern.compile(
            "<h2[^>]*>\\s*<a[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", Pattern.DOTALL);
    private static final Pattern RESULT_SNIPPET = Pattern.compile(
            "<p[^>]*>(.*?)</p>", Pattern.DOTALL);
    private static final Pattern TAGS = Pattern.compile("<[^>]+>", Pattern.DOTALL);
    private static final Pattern SCRIPT = Pattern.compile(
            "<(script|style|noscript)[^>]*>.*?</\\1>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern BLOCKS = Pattern.compile(
            "<(br|/p|/div|/li|/tr|/h[1-6]|/section|/article)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern META_CHARSET = Pattern.compile(
            "charset\\s*=\\s*[\"']?([a-zA-Z0-9_-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMERIC_ENTITY = Pattern.compile("&#(x?)([0-9a-fA-F]+);");

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Tool(description = "联网搜索网页，返回标题、链接和摘要。查最新消息、资料、教程、价格等自己不知道的内容时用；"
            + "想要更多细节，再对感兴趣的链接调用 fetchWebPage")
    public String webSearch(
            @ToolParam(description = "搜索关键词，写得具体一点，例如「DeepSeek V4 什么时候发布」") String query,
            @ToolParam(description = "要几条结果，默认 5，最多 10", required = false) Integer count
    ) {
        String keyword = query == null ? "" : query.trim();
        if (keyword.isEmpty()) {
            return "错误：搜索关键词不能为空。";
        }
        int limit = count == null ? 5 : Math.max(1, Math.min(10, count));

        String url = "https://cn.bing.com/search?q=" + URLEncoder.encode(keyword, StandardCharsets.UTF_8)
                + "&setlang=zh-CN&count=" + (limit * 2);
        String html;
        try {
            html = get(url);
        } catch (Exception e) {
            return "搜索失败：连不上必应（" + e.getMessage() + "），检查一下网络或稍后再试。";
        }

        List<String> lines = parseResults(html, limit);
        if (lines.isEmpty()) {
            return "没搜到「" + keyword + "」的结果，换个说法再试。";
        }
        StringBuilder sb = new StringBuilder("搜索「").append(keyword).append("」的前 ")
                .append(lines.size()).append(" 条结果：\n");
        for (String line : lines) {
            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    @Tool(description = "打开一个网页并提取正文文字，配合 webSearch 使用：先搜到链接，再打开看具体内容")
    public String fetchWebPage(
            @ToolParam(description = "网页地址，必须 http 或 https 开头") String url
    ) {
        String target = url == null ? "" : url.trim();
        if (!target.startsWith("http://") && !target.startsWith("https://")) {
            return "错误：只能打开 http 或 https 开头的网址。";
        }
        try {
            HttpResponse<byte[]> response = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(target))
                            .timeout(Duration.ofSeconds(20))
                            .header("User-Agent", UA)
                            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                return "打不开这个网页：接口返回 " + response.statusCode() + "。";
            }
            byte[] bytes = response.body();
            if (bytes.length > MAX_PAGE_BYTES) {
                return "网页太大（超过 2MB），不读了，换个更具体的页面试试。";
            }
            String html = new String(bytes, charsetOf(response, bytes));
            String text = htmlToText(html);
            if (text.isBlank()) {
                return "网页里没读到正文，可能是纯图片或者需要脚本渲染，换一个链接试试。";
            }
            return "网页 " + target + " 的正文：\n" + text;
        } catch (Exception e) {
            return "打开网页失败：" + e.getMessage();
        }
    }

    // ==================== 内部实现 ====================

    /** 把必应的结果列表拆成「标题 / 链接 / 摘要」 */
    private List<String> parseResults(String html, int limit) {
        List<String> lines = new ArrayList<>();
        Matcher blocks = RESULT_BLOCK.matcher(html);
        int index = 0;
        while (blocks.find() && lines.size() < limit) {
            String block = blocks.group();
            Matcher link = RESULT_LINK.matcher(block);
            if (!link.find()) {
                continue;
            }
            String url = decodeBingLink(link.group(1));
            String title = clean(link.group(2));
            if (title.isBlank() || url.isBlank()) {
                continue;
            }
            String snippet = "";
            Matcher text = RESULT_SNIPPET.matcher(block);
            while (text.find()) {
                String candidate = clean(text.group(1));
                if (candidate.length() > snippet.length()) {
                    snippet = candidate;
                }
            }
            index++;
            StringBuilder line = new StringBuilder();
            line.append(index).append(". ").append(title).append("\n   ").append(url);
            if (!snippet.isBlank()) {
                line.append("\n   ").append(snippet);
            }
            lines.add(line.toString());
        }
        return lines;
    }

    /** 必应偶尔给的是跳转链接，把里面的真实地址解出来 */
    private static String decodeBingLink(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        String value = url.trim();
        int start = value.indexOf("u=a1");
        if (start < 0 || !value.contains("bing.com/ck/a")) {
            return value;
        }
        int end = value.indexOf('&', start);
        String encoded = value.substring(start + 2, end < 0 ? value.length() : end);
        try {
            byte[] raw = Base64.getUrlDecoder().decode(encoded.substring(2));
            String decoded = new String(raw, StandardCharsets.UTF_8);
            return decoded.startsWith("http") ? decoded : value;
        } catch (Exception e) {
            return value;
        }
    }

    private String get(String url) throws Exception {
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(20))
                        .header("User-Agent", UA)
                        .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("接口返回 " + response.statusCode());
        }
        return response.body();
    }

    /** 网页字节流用什么编码：先看响应头，再看页面里的 meta，最后当 UTF-8 */
    private static Charset charsetOf(HttpResponse<?> response, byte[] bytes) {
        String header = response.headers().firstValue("content-type").orElse("");
        Matcher fromHeader = META_CHARSET.matcher(header);
        if (fromHeader.find()) {
            Charset charset = safeCharset(fromHeader.group(1));
            if (charset != null) {
                return charset;
            }
        }
        String head = new String(bytes, 0, Math.min(bytes.length, 2048), StandardCharsets.ISO_8859_1);
        Matcher fromMeta = META_CHARSET.matcher(head);
        if (fromMeta.find()) {
            Charset charset = safeCharset(fromMeta.group(1));
            if (charset != null) {
                return charset;
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static Charset safeCharset(String name) {
        try {
            return Charset.forName(name.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** 去脚本样式、去标签、去多余空行，得到能读的正文 */
    private static String htmlToText(String html) {
        if (html == null) {
            return "";
        }
        String text = COMMENT.matcher(html).replaceAll(" ");
        text = SCRIPT.matcher(text).replaceAll(" ");
        text = BLOCKS.matcher(text).replaceAll("\n");
        text = TAGS.matcher(text).replaceAll(" ");
        text = decodeEntities(text);
        StringBuilder sb = new StringBuilder();
        for (String line : text.split("\n")) {
            String value = line.replaceAll("[ \\t\\u00a0]+", " ").trim();
            if (!value.isEmpty()) {
                sb.append(value).append("\n");
            }
        }
        String result = sb.toString().trim();
        return result.length() <= MAX_PAGE_CHARS ? result : result.substring(0, MAX_PAGE_CHARS) + "\n…（后面还有内容，已省略）";
    }

    private static String clean(String html) {
        if (html == null) {
            return "";
        }
        return decodeEntities(TAGS.matcher(html).replaceAll(""))
                .replaceAll("[\\s\\u00a0]+", " ")
                .trim();
    }

    private static String decodeEntities(String text) {
        String value = text.replace("&nbsp;", " ")
                .replace("&ensp;", " ")
                .replace("&emsp;", " ")
                .replace("&middot;", "·")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&ldquo;", "“")
                .replace("&rdquo;", "”")
                .replace("&hellip;", "…")
                .replace("&mdash;", "—")
                .replace("&ndash;", "–");
        return decodeNumericEntities(value);
    }

    /** 把 &#0183; / &#x27; 这类数字实体转回字符 */
    private static String decodeNumericEntities(String text) {
        Matcher matcher = NUMERIC_ENTITY.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String code = matcher.group(2);
            try {
                int point = Integer.parseInt(code, matcher.group(1).isEmpty() ? 10 : 16);
                String replacement = new String(Character.toChars(point));
                matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            } catch (Exception ignored) {
                matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group()));
            }
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
