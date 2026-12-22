package tools;

import com.example.ai_pet_demo.Service.DocumentService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 文档库工具：让清月能直接读写用户在页面上传的文档。
 *
 * 和 FileTools 的区别：FileTools 能碰任意路径，这四个只在文档库里操作，
 * 用户说「把周报改短一点」时模型就用这几个，不会误碰别处的文件。
 */
@Component
public class DocumentTools {

    private final DocumentService documents;

    public DocumentTools(DocumentService documents) {
        this.documents = documents;
    }

    @Tool(description = "列出用户文档库里的所有文档名称")
    public String listDocuments() {
        var list = documents.list();
        if (list.isEmpty()) {
            return "文档库现在是空的";
        }
        StringBuilder text = new StringBuilder("文档库里有这些文档：\n");
        for (DocumentService.DocumentInfo info : list) {
            text.append("- ").append(info.name()).append("（").append(kb(info.size())).append("）\n");
        }
        return text.toString().trim();
    }

    @Tool(description = "读取文档库里某份文档的全部文字内容；修改前先用它看原文")
    public String readDocument(
            @ToolParam(description = "文档名，例如 周报.md 或 方案.docx") String name
    ) {
        try {
            String content = documents.read(name);
            return content.isBlank() ? "（这份文档是空的）" : content;
        } catch (Exception e) {
            return "读不到文档「" + name + "」：" + e.getMessage() + "，可以先用 listDocuments 看看有哪些文档";
        }
    }

    @Tool(description = "把文档库里某份文档的整体内容替换为新的文字；用户要求改文档时使用，要给出改完的完整内容")
    public String writeDocument(
            @ToolParam(description = "要改的文档名") String name,
            @ToolParam(description = "改完之后的完整文档内容，纯文本") String content
    ) {
        try {
            DocumentService.DocumentInfo info = documents.write(name, content);
            return "已保存「" + info.name() + "」，现在 " + kb(info.size());
        } catch (Exception e) {
            return "保存失败：" + e.getMessage();
        }
    }

    @Tool(description = "在文档库里新建一份文档；同名文档会被覆盖")
    public String createDocument(
            @ToolParam(description = "新文档名，要带扩展名，例如 会议记录.md") String name,
            @ToolParam(description = "文档内容，纯文本") String content
    ) {
        try {
            DocumentService.DocumentInfo info = documents.create(name, content);
            return "已创建「" + info.name() + "」，当前 " + kb(info.size());
        } catch (Exception e) {
            return "创建失败：" + e.getMessage();
        }
    }

    private static String kb(long size) {
        if (size < 1024) {
            return size + " B";
        }
        return (size / 1024) + " KB";
    }
}
