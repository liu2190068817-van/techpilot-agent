package com.techpilot.rag;

public record RetrievedChunk(
        long chunkId,
        long documentId,
        String documentTitle,
        String department,
        String sectionTitle,
        String content,
        double vectorScore,
        double ftsScore,
        double rrfScore
) {}
