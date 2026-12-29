package com.techpilot.controller;

import com.techpilot.llm.LlmClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/health")
public class HealthController {

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final LlmClient llmClient;

    public HealthController(JdbcTemplate jdbcTemplate, StringRedisTemplate redisTemplate, LlmClient llmClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.llmClient = llmClient;
    }

    @GetMapping
    public Map<String, Object> health() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "UP");

        boolean pgOk = false;
        boolean pgvectorOk = false;
        try {
            Integer one = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            pgOk = (one != null && one == 1);
            Integer vecExt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM pg_extension WHERE extname = 'vector'", Integer.class);
            pgvectorOk = (vecExt != null && vecExt > 0);
        } catch (Exception e) {
            result.put("postgresError", e.getMessage());
        }

        boolean redisOk = false;
        try {
            String pong = redisTemplate.getConnectionFactory().getConnection().ping();
            redisOk = "PONG".equalsIgnoreCase(pong);
        } catch (Exception e) {
            result.put("redisError", e.getMessage());
        }

        result.put("postgres", pgOk);
        result.put("pgvector", pgvectorOk);
        result.put("redis", redisOk);
        result.put("llmConfigured", llmClient.isConfigured());
        return result;
    }
}
