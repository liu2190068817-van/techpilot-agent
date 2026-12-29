package com.techpilot.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HybridRrfFusionTest {

    @Test
    void shouldBoostDocumentRankedInBothVectorAndFts() {
        HybridRagService service = new HybridRagService(null, null, null, null, null, null);

        RetrievedChunk docA = new RetrievedChunk(1L, 10L, "规范A", "all", "章节1", "内容A", 0.88, 0.0, 0.0);
        RetrievedChunk docB = new RetrievedChunk(2L, 10L, "规范B", "all", "章节2", "内容B", 0.80, 0.0, 0.0);
        RetrievedChunk docB_fts = new RetrievedChunk(2L, 10L, "规范B", "all", "章节2", "内容B", 0.0, 0.75, 0.0);
        RetrievedChunk docC_fts = new RetrievedChunk(3L, 11L, "规范C", "all", "章节3", "内容C", 0.0, 0.60, 0.0);

        List<RetrievedChunk> fused = service.fuseWithRrf(
                List.of(docA, docB),
                List.of(docB_fts, docC_fts),
                60,
                3
        );

        assertThat(fused).hasSize(3);
        // docB 在向量排第 2、全文排第 1，双路命中 RRF 分数最高，应跃升至第 1 名
        assertThat(fused.get(0).chunkId()).isEqualTo(2L);
        assertThat(fused.get(0).vectorScore()).isEqualTo(0.80);
        assertThat(fused.get(0).ftsScore()).isEqualTo(0.75);
        assertThat(fused.get(0).rrfScore()).isGreaterThan(fused.get(1).rrfScore());
    }
}
