package com.example.ai_pet_demo.Service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 情绪素材：用户把不同语气的参考音频按情绪分文件夹放在一个根目录里，
 * 形如「情绪分类\开心\太好了.wav」，wav 文件名就是这段参考音频说的那句话（没有配套 txt）。
 *
 * 这里只做两件事：
 * - scan：扫出根目录下每个情绪有哪些 wav，给合成和页面看
 * - ruleOf：模型没给情绪标签时，按关键词/标点猜一个（纯本地，不调模型）
 *
 * 目录不存在、读不了都静默返回空，情绪判断失败不能拖累合成。
 */
@Service
public class EmotionService {

    private static final Logger log = LoggerFactory.getLogger(EmotionService.class);
    /** 规则都判不出来时的兜底情绪名 */
    private static final String DEFAULT_EMOTION = "默认";

    /**
     * 本地规则表，按顺序匹配，先命中的先用。
     * 顺序有讲究：疑问放最前（问句用什么语气都不对），卖萌的语气词放后面免得抢跑。
     */
    private static final Map<String, List<String>> RULES = new LinkedHashMap<>();

    static {
        RULES.put("疑问", List.of("？", "?", "吗", "呢", "怎么", "为什么", "是不是"));
        RULES.put("抱歉", List.of("对不起", "抱歉", "不好意思"));
        RULES.put("关心", List.of("小心", "注意", "别累", "照顾好", "还好吗"));
        RULES.put("疲惫", List.of("累了", "好困", "困", "睡觉"));
        RULES.put("悲伤", List.of("难过", "伤心", "哭", "遗憾"));
        RULES.put("委屈", List.of("欺负", "委屈"));
        RULES.put("卖萌", List.of("喵", "啦啦", "呀", "嘿嘿"));
        RULES.put("自嘲", List.of("太笨", "废物", "我不行", "又搞砸"));
        RULES.put("开心", List.of("哈哈", "开心", "太好了", "耶", "棒"));
        RULES.put("热情", List.of("！", "!", "太棒", "欢迎", "加油"));
        RULES.put("温柔", List.of("陪你", "慢慢来"));
    }

    // ==================== 对外接口 ====================

    /**
     * 扫描情绪素材目录：一级子目录算一个情绪，只收里面有 wav 的，文件名排好序返回。
     * 目录为空、不存在、读不了都返回空表。
     */
    public Map<String, List<String>> scan(String root) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (root == null || root.isBlank()) {
            return result;
        }
        Path dir;
        try {
            dir = Path.of(root.trim());
        } catch (Exception e) {
            log.debug("情绪素材目录路径不合法（{}）：{}", root, e.getMessage());
            return result;
        }
        if (!Files.isDirectory(dir)) {
            return result;
        }
        List<Path> folders = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.filter(Files::isDirectory).forEach(folders::add);
        } catch (Exception e) {
            log.debug("情绪素材目录读取失败（{}）：{}", dir, e.getMessage());
            return result;
        }
        // 按文件夹名排序，页面上和兜底取值都稳定
        folders.sort(Comparator.comparing(path -> path.getFileName().toString()));
        for (Path folder : folders) {
            List<String> wavs = wavs(folder);
            if (!wavs.isEmpty()) {
                result.put(folder.getFileName().toString(), wavs);
            }
        }
        return result;
    }

    /**
     * 按本地规则猜情绪：只返回 available 里真有的情绪，猜不出来返回 null。
     * available 是扫描出来的情绪名，text 是准备念出来的正文（已经去掉标签）。
     */
    public String ruleOf(String text, Set<String> available) {
        if (text == null || text.isBlank() || available == null || available.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, List<String>> rule : RULES.entrySet()) {
            if (!available.contains(rule.getKey())) {
                continue;
            }
            for (String word : rule.getValue()) {
                if (text.contains(word)) {
                    return rule.getKey();
                }
            }
        }
        // 什么规则都没命中：有「默认」就用它，没有就交给上层用配置的兜底情绪
        return available.contains(DEFAULT_EMOTION) ? DEFAULT_EMOTION : null;
    }

    // ==================== 内部实现 ====================

    /** 某个情绪目录下的 wav 文件名，按名字排序；读不了就当没有 */
    private static List<String> wavs(Path folder) {
        List<String> names = new ArrayList<>();
        try (var stream = Files.list(folder)) {
            stream.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.toLowerCase(Locale.ROOT).endsWith(".wav"))
                    .sorted()
                    .forEach(names::add);
        } catch (Exception e) {
            log.debug("情绪素材读取失败（{}）：{}", folder, e.getMessage());
        }
        return names;
    }
}
