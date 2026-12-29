package com.techpilot.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.techpilot.rag.HybridRagService;
import com.techpilot.rag.HybridSearchResult;
import com.techpilot.rag.RetrievedChunk;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 工具 1：企业知识库混合检索工具（向量 + 全文 + RRF + 部门权限隔离 + 阈值拒答）。
 */
@Component
public class KnowledgeSearchTool implements AgentTool {

    private final HybridRagService hybridRagService;

    public KnowledgeSearchTool(HybridRagService hybridRagService) {
        this.hybridRagService = hybridRagService;
    }

    @Override
    public String name() {
        return "search_knowledge_base";
    }

    @Override
    public String description() {
        return "检索企业研发与运维知识库（规范文档、故障排查 SOP、错误码手册、发布回滚流程、安全规范）。当用户询问技术规范、错误码含义、排查步骤或公司内部流程时必须优先调用此工具。";
    }

    @Override
    public String parametersSchemaJson() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "query": {
                      "type": "string",
                      "minLength": 1,
                      "maxLength": 300,
                      "description": "用于检索知识库的精炼查询词，可保留精确错误码或配置项名"
                    }
                  },
                  "required": ["query"],
                  "additionalProperties": false
                }
                """;
    }

    @Override
    public ToolExecutionResult execute(JsonNode arguments, ToolContext context) {
        long start = System.currentTimeMillis();
        String query = arguments.path("query").asText();
        HybridSearchResult result = hybridRagService.hybridSearch(query, context.department());
        long latency = System.currentTimeMillis() - start;

        if (result.refused()) {
            String msg = "[RAG_REFUSED] " + result.refusalReason()
                    + "。请明确告知用户：当前企业知识库中未检索到与该问题相关的可靠依据（或无权访问该部门文档），不要凭空编造。";
            return ToolExecutionResult.okWithCitations(name(), msg, latency, true, List.of());
        }

        StringBuilder sb = new StringBuilder();
        sb.append("检索到 ").append(result.chunks().size()).append(" 条高相关文档切片（回答时请用 [1][2] 标注引用来源）：\n");
        for (int i = 0; i < result.chunks().size(); i++) {
            RetrievedChunk c = result.chunks().get(i);
            sb.append(String.format(
                    "[%d] 文档《%s》｜章节：%s｜部门：%s｜向量分：%.3f｜关键词分：%.3f｜RRF：%.4f\n%s\n\n",
                    i + 1, c.documentTitle(), c.sectionTitle(), c.department(),
                    c.vectorScore(), c.ftsScore(), c.rrfScore(), c.content()
            ));
        }
        return ToolExecutionResult.okWithCitations(name(), sb.toString(), latency, false, result.chunks());
    }
}
