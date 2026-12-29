package com.techpilot.rag;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 标题感知 + 段落递归文档切分器（支持 Overlap 重叠窗口）。
 * 先按 Markdown 标题（# / ## / ###）切分语义章节并保留章节名，
 * 再对超长章节按空行段落、句号换行递归切分，相邻块保留 overlap 字符防止上下文割裂。
 */
@Component
public class TextChunker {

    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,4})\\s+(.+)$");

    public record TextChunk(int index, String sectionTitle, String content) {}

    public List<TextChunk> split(String text, int chunkSize, int chunkOverlap) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        int safeChunkSize = Math.max(120, chunkSize);
        int safeOverlap = Math.min(Math.max(0, chunkOverlap), safeChunkSize / 3);

        List<Section> sections = splitByHeadings(text);
        List<TextChunk> chunks = new ArrayList<>();
        int index = 0;

        for (Section section : sections) {
            List<String> pieces = recursiveSplit(section.body(), safeChunkSize, safeOverlap);
            for (String piece : pieces) {
                String trimmed = piece.trim();
                if (!trimmed.isEmpty()) {
                    chunks.add(new TextChunk(index++, section.title(), trimmed));
                }
            }
        }
        return chunks;
    }

    private List<Section> splitByHeadings(String text) {
        String normalized = text.replace("\r\n", "\n").replace("\r", "\n");
        String[] lines = normalized.split("\n");
        List<Section> sections = new ArrayList<>();

        String currentTitle = "概述";
        StringBuilder currentBody = new StringBuilder();

        for (String line : lines) {
            Matcher m = HEADING_PATTERN.matcher(line.trim());
            if (m.matches()) {
                if (!currentBody.isEmpty()) {
                    sections.add(new Section(currentTitle, currentBody.toString().trim()));
                    currentBody.setLength(0);
                }
                currentTitle = m.group(2).trim();
                currentBody.append(line).append("\n");
            } else {
                currentBody.append(line).append("\n");
            }
        }
        if (!currentBody.isEmpty()) {
            sections.add(new Section(currentTitle, currentBody.toString().trim()));
        }
        return sections;
    }

    private List<String> recursiveSplit(String text, int chunkSize, int overlap) {
        List<String> result = new ArrayList<>();
        if (text.length() <= chunkSize) {
            result.add(text);
            return result;
        }

        // 先按双换行（段落）拆分，再合并到不超过 chunkSize，超长段落按字符滑窗切分
        String[] paragraphs = text.split("\n\\s*\n");
        StringBuilder buffer = new StringBuilder();

        for (String para : paragraphs) {
            String p = para.trim();
            if (p.isEmpty()) {
                continue;
            }
            if (p.length() > chunkSize) {
                if (!buffer.isEmpty()) {
                    result.add(buffer.toString().trim());
                    buffer.setLength(0);
                }
                result.addAll(splitBySlidingWindow(p, chunkSize, overlap));
                continue;
            }
            if (buffer.length() + p.length() + 2 > chunkSize && !buffer.isEmpty()) {
                String emitted = buffer.toString().trim();
                result.add(emitted);
                buffer.setLength(0);
                if (overlap > 0 && emitted.length() > overlap) {
                    buffer.append(emitted.substring(emitted.length() - overlap)).append("\n");
                }
            }
            if (!buffer.isEmpty()) {
                buffer.append("\n\n");
            }
            buffer.append(p);
        }

        if (!buffer.isEmpty()) {
            result.add(buffer.toString().trim());
        }
        return result;
    }

    private List<String> splitBySlidingWindow(String text, int chunkSize, int overlap) {
        List<String> pieces = new ArrayList<>();
        int start = 0;
        int step = Math.max(1, chunkSize - overlap);
        while (start < text.length()) {
            int end = Math.min(text.length(), start + chunkSize);
            if (end < text.length()) {
                // 尽量在句号、分号或换行处断句
                int breakPos = findBestBreakPoint(text, start, end);
                if (breakPos > start + chunkSize / 2) {
                    end = breakPos;
                }
            }
            pieces.add(text.substring(start, end).trim());
            if (end >= text.length()) {
                break;
            }
            start = Math.max(start + 1, end - overlap);
            if (start >= text.length() || (end - start) > step + overlap) {
                start = Math.min(text.length(), start + step);
            }
        }
        return pieces;
    }

    private int findBestBreakPoint(String text, int start, int end) {
        for (int i = end - 1; i > start + (end - start) / 2; i--) {
            char c = text.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '\n' || c == ';' || c == '.') {
                return i + 1;
            }
        }
        return end;
    }

    private record Section(String title, String body) {}
}
