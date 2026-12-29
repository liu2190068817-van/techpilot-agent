package com.techpilot.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TextChunkerTest {

    private final TextChunker chunker = new TextChunker();
    private final ChineseTextTokenizer tokenizer = new ChineseTextTokenizer();

    @Test
    void shouldSplitByMarkdownHeadingsAndPreserveOverlap() {
        String md = """
                # 分布式锁规范
                本规范适用于核心交易链路。

                ## 1. 超时配置
                Redisson 分布式锁默认看门狗续期时间为 30 秒，禁止在未知耗时任务中硬编码短 leaseTime。
                """ + "重复规范说明用于触发段落切分测试。".repeat(30) + """

                ## 2. 错误码 ERR_REDIS_LOCK_TIMEOUT
                当出现 ERR_REDIS_LOCK_TIMEOUT 时，优先检查 Redis 慢查询与业务线程池饥饿。
                """;

        List<TextChunker.TextChunk> chunks = chunker.split(md, 200, 40);
        assertThat(chunks).hasSizeGreaterThanOrEqualTo(3);
        assertThat(chunks).anyMatch(c -> c.sectionTitle().contains("ERR_REDIS_LOCK_TIMEOUT"));
    }

    @Test
    void shouldTokenizeChineseAndExactErrorCode() {
        String tokens = tokenizer.tokenizeForIndex("排查 ERR_REDIS_LOCK_TIMEOUT 分布式锁超时问题");
        assertThat(tokens).contains("err_redis_lock_timeout");
        assertThat(tokens).contains("分布");
        assertThat(tokens).contains("超时");

        String tsQuery = tokenizer.buildTsQuery("ERR_REDIS_LOCK_TIMEOUT 怎么处理");
        assertThat(tsQuery).contains("err_redis_lock_timeout");
        assertThat(tsQuery).contains("|");
    }
}
