package local.shadow.boot;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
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
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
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
    private static final RedisScript<List> LIVE = RedisScript.of("""
            local replication = redis.call('INFO', 'replication')
            if string.match(replication, 'role:(%a+)') ~= 'master' then
              return redis.error_reply('Readiness requires the writable Redis primary')
            end
            local server = redis.call('INFO', 'server')
            local generation = string.match(server, 'run_id:(%x+)') .. ':' ..
                               string.match(replication, 'master_replid:(%x+)')
            local result = {generation}
            for i = 1, #KEYS, 2 do
              local owner = redis.call('GET', KEYS[i])
              local ttl = redis.call('PTTL', KEYS[i])
              local window = redis.call('GET', KEYS[i + 1])
              table.insert(result, owner or '')
              table.insert(result, tostring(ttl))
              table.insert(result, window or '')
            end
            return result
            """, List.class);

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
    public void release() {
        redis.execute(RELEASE, List.of(lease(instance)), owner);
    }

    @Override
    public void publish(String member, long start, String data) throws IOException {
        if (!Long.valueOf(1).equals(redis.execute(PUBLISH, List.of(lease(member), key(member, start)), owner,
                Long.toString(start + expirationOffset), owner + ":" + data))) {
            throw new IOException("Readiness instance lease expired");
        }
    }

    @Override
    public LiveEvidence liveEvidence(Set<String> expected, long start) throws IOException {
        var members = new ArrayList<>(expected);
        var keys = new ArrayList<String>(members.size() * 2);
        for (String member : members) {
            keys.add(lease(member));
            keys.add(key(member, start));
        }
        List<?> result = redis.execute(LIVE, keys);
        if (result == null || result.size() != 1 + 3 * members.size()) {
            throw new IOException("Invalid Redis readiness response");
        }
        var owners = new HashMap<String, String>();
        var windows = new HashMap<String, String>();
        long lifetime = Long.MAX_VALUE;
        for (int i = 0; i < members.size(); i++) {
            String member = members.get(i);
            String active = (String) result.get(1 + 3 * i);
            long leaseMillis = Long.parseLong((String) result.get(2 + 3 * i));
            String data = (String) result.get(3 + 3 * i);
            if (leaseMillis > 0 && active.length() == 36) {
                owners.put(member, active);
                lifetime = Math.min(lifetime, leaseMillis);
                if (!data.isEmpty()) {
                    windows.put(member, data.startsWith(active + ":") ? data.substring(37) : CONFLICT);
                }
            }
        }
        return new LiveEvidence((String) result.get(0), owners, windows, lifetime);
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
