package com.techpilot.rag;

import java.util.List;

public record HybridSearchResult(
        String query,
        String department,
        boolean refused,
        String refusalReason,
        List<RetrievedChunk> chunks
) {}
