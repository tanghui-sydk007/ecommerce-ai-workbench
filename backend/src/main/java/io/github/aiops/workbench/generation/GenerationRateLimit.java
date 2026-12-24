package io.github.aiops.workbench.generation;

import java.util.List;
import java.util.UUID;

import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/** Redis grants short-lived rate permits only. Failure to confirm either bucket pauses the attempt. */
@Lazy
@Component
class GenerationRateLimit {
    // One token per second, up to the burst limit. Use Redis time across application processes.
    private static final DefaultRedisScript<Long> CONSUME = new DefaultRedisScript<>("""
            local capacity = tonumber(ARGV[1])
            local now = tonumber(redis.call('TIME')[1])
            local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'last')
            local tokens = tonumber(bucket[1]) or capacity
            local previous = tonumber(bucket[2]) or now
            tokens = math.min(capacity, tokens + math.max(0, now - previous))
            if tokens < 1 then return 0 end
            redis.call('HSET', KEYS[1], 'tokens', tokens - 1, 'last', now)
            redis.call('EXPIRE', KEYS[1], capacity * 2)
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    GenerationRateLimit(StringRedisTemplate redis) {
        this.redis = redis;
    }

    boolean allow(UUID merchant, FixedCapability capability) {
        try {
            return consume("workbench:demo:" + merchant + ":" + capability.name(), 60)
                    && consume("workbench:demo:shared:fixed-v1", 300);
        } catch (DataAccessException | IllegalStateException failure) {
            return false;
        }
    }

    boolean allowCapability(UUID merchant, String capabilityCode, int capacity) {
        if (merchant == null || capabilityCode == null || capabilityCode.isBlank() || capacity < 1) return false;
        try {
            return consume("workbench:ai:" + merchant + ":" + capabilityCode, capacity)
                    && consume("workbench:ai:shared:runtime-v1", 300);
        } catch (DataAccessException | IllegalStateException failure) {
            return false;
        }
    }

    private boolean consume(String key, int capacity) {
        return Long.valueOf(1).equals(redis.execute(CONSUME, List.of(key), Integer.toString(capacity)));
    }
}
