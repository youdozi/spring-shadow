package local.shadow.boot;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

final class RedisReadinessWindowStore implements ReadinessWindowStore {
    private static final RedisScript<Long> LEASE = RedisScript.of("""
            local previous = redis.call('GET', KEYS[1])
            if not previous or previous == ARGV[1] then
              redis.call('PSETEX', KEYS[1], ARGV[2], ARGV[1])
              if not previous then return 2 end
              return 1
            end
            return 0
            """, Long.class);
    private static final RedisScript<Long> PUBLISH = RedisScript.of("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            local previous = redis.call('GET', KEYS[2])
            if not previous then
              redis.call('SET', KEYS[2], ARGV[3], 'PXAT', ARGV[2])
            elseif previous ~= ARGV[3] and previous ~= 'conflict' then
              redis.call('SET', KEYS[2], 'conflict', 'PXAT', ARGV[2])
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final String prefix;
    private final String instance;
    private final String owner = UUID.randomUUID().toString();
    private final long expirationOffset;
    private final String heartbeatMillis;

    RedisReadinessWindowStore(StringRedisTemplate redis, String cohort, String instance, Duration ttl,
                              Duration heartbeat) {
        this.redis = redis;
        this.prefix = "shadow:readiness:{" + cohort + "}:";
        this.instance = instance;
        expirationOffset = ttl.toMillis();
        heartbeatMillis = Long.toString(heartbeat.toMillis());
    }

    @Override
    public boolean renew() throws IOException {
        Long renewed = redis.execute(LEASE, List.of(lease(instance)), owner, heartbeatMillis);
        if (renewed == null || renewed == 0) {
            throw new IOException("Readiness instance lease is in use");
        }
        return renewed == 2;
    }

    @Override
    public void publish(String member, long start, String data) throws IOException {
        if (!Long.valueOf(1).equals(redis.execute(PUBLISH, List.of(lease(member), key(member, start)), owner,
                Long.toString(start + expirationOffset), owner + ":" + data))) {
            throw new IOException("Readiness instance lease expired");
        }
    }

    @Override
    public String read(String member, long start, boolean live) throws IOException {
        String data;
        String active = null;
        if (live) {
            var values = redis.opsForValue().multiGet(List.of(lease(member), key(member, start)));
            if (values == null || values.size() != 2 || values.get(0) == null) {
                return CONFLICT;
            }
            active = values.get(0) + ":";
            data = values.get(1);
        } else {
            data = redis.opsForValue().get(key(member, start));
        }
        if (data == null) {
            return null;
        }
        if (data.length() < 37 || data.charAt(36) != ':' || live && !data.startsWith(active)) {
            return CONFLICT;
        }
        return data.substring(37);
    }

    private String lease(String member) {
        return prefix + "lease:" + member;
    }

    private String key(String member, long start) {
        return prefix + "window:" + start + ":" + member;
    }
}
