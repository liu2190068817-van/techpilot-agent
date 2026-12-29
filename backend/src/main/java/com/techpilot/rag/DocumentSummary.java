package com.techpilot.rag;

import java.time.LocalDateTime;

public record DocumentSummary(
        long id,
        String title,
        String fileName,
        String fileType,
        String department,
        int chunkCount,
        LocalDateTime createdAt
) {}
