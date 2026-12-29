package com.techpilot.rag;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 文档解析器：支持 Markdown (.md)、纯文本 (.txt) 与 PDF (.pdf)。
 */
@Component
public class DocumentParser {

    public ParsedDocument parse(String fileName, byte[] content) {
        if (fileName == null || content == null || content.length == 0) {
            throw new IllegalArgumentException("上传文件内容不能为空");
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) {
            return new ParsedDocument(extractTitle(fileName), "pdf", parsePdf(content));
        }
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
            return new ParsedDocument(extractTitle(fileName), "markdown", new String(content, StandardCharsets.UTF_8));
        }
        if (lower.endsWith(".txt")) {
            return new ParsedDocument(extractTitle(fileName), "txt", new String(content, StandardCharsets.UTF_8));
        }
        throw new IllegalArgumentException("暂不支持的文件类型，仅支持 .md / .pdf / .txt: " + fileName);
    }

    private String parsePdf(byte[] bytes) {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(doc);
        } catch (IOException e) {
            throw new IllegalStateException("PDF 解析失败: " + e.getMessage(), e);
        }
    }

    private String extractTitle(String fileName) {
        int slash = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\'));
        String base = slash >= 0 ? fileName.substring(slash + 1) : fileName;
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    public record ParsedDocument(String title, String fileType, String text) {}
}
