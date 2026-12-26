package tools;

import com.example.ai_pet_demo.Service.SkillsService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 技能库工具（Agent Skills 渐进式披露）：
 * - 系统提示词里只有启用技能的 name + description 索引；
 * - loadSkill 取 SKILL.md 正文和随包文件清单；
 * - readSkillResource 按需读 references/、scripts/ 等随包文件。
 */
@Component
public class SkillTools {

    private final SkillsService skills;

    public SkillTools(SkillsService skills) {
        this.skills = skills;
    }

    @Tool(description = "列出技能库里的所有技能（名称、标识、用途、启用状态、随包文件数）")
    public String listSkills() {
        return skills.index();
    }

    @Tool(description = "读取某个技能的完整说明（SKILL.md 正文）和随包文件清单；遇到技能库里适合当前任务的技能时，先调用它拿到做法再照做")
    public String loadSkill(
            @ToolParam(description = "技能标识 name、标题或编号，例如 zip-archive 或 压缩包处理") String name
    ) {
        return skills.read(name);
    }

    @Tool(description = "读取技能随包文件的内容（references/、scripts/、assets/ 等）；只在 loadSkill 返回的随包文件清单里有的文件才需要读")
    public String readSkillResource(
            @ToolParam(description = "技能标识 name、标题或编号") String skill,
            @ToolParam(description = "随包文件的相对路径，例如 references/failure-patterns.md") String path
    ) {
        return skills.readResource(skill, path);
    }
}
