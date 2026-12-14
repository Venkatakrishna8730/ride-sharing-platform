package com.rideplatform.matching.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideplatform.matching.model.MatchContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class RedisClaimService {

    private static final String CLAIM_KEY_PREFIX = "claim:driver:";
    private static final String OFFER_KEY_PREFIX = "match:offer:";
    private static final String CONTEXT_KEY_PREFIX = "match:ctx:";
    private static final String REJECTED_KEY_PREFIX = "trip:rejected:";

    private static final DefaultRedisScript<Long> RELEASE_CLAIM_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private static final DefaultRedisScript<Long> PROMOTE_CLAIM_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then redis.call('set', KEYS[1], ARGV[2], 'EX', tonumber(ARGV[3])) return 1 else return 0 end",
            Long.class
    );

    private static final DefaultRedisScript<Long> CONSUME_OFFER_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    /**
     * Step 8: Atomic driver claim via SET claim:driver:{id} {tripId} NX PX {ttlMs}.
     */
    public boolean tryClaimDriver(String driverId, String tripId, long ttlMs) {
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(
                CLAIM_KEY_PREFIX + driverId,
                tripId,
                Duration.ofMillis(ttlMs)
        );
        return Boolean.TRUE.equals(acquired);
    }

    /**
     * Safely releases claim only if still owned by tripId.
     */
    public boolean releaseClaim(String driverId, String tripId) {
        Long deleted = redisTemplate.execute(
                RELEASE_CLAIM_SCRIPT,
                List.of(CLAIM_KEY_PREFIX + driverId),
                tripId
        );
        return deleted != null && deleted > 0;
    }

    /**
     * Atomically promotes an offer claim to an active ON_TRIP lock so concurrent stale FindNearby results cannot re-claim.
     */
    public boolean promoteClaimToOnTrip(String driverId, String tripId, long ttlSeconds) {
        Long promoted = redisTemplate.execute(
                PROMOTE_CLAIM_SCRIPT,
                List.of(CLAIM_KEY_PREFIX + driverId),
                tripId,
                "ON_TRIP:" + tripId,
                String.valueOf(ttlSeconds)
        );
        return promoted != null && promoted > 0;
    }

    public String getClaimOwner(String driverId) {
        return redisTemplate.opsForValue().get(CLAIM_KEY_PREFIX + driverId);
    }

    public void setActiveOffer(String tripId, String driverId, long ttlMs) {
        redisTemplate.opsForValue().set(
                OFFER_KEY_PREFIX + tripId,
                driverId,
                Duration.ofMillis(ttlMs)
        );
    }

    /**
     * Atomically consumes the active offer if it belongs to driverId (prevents accept/timeout race).
     */
    public boolean consumeActiveOffer(String tripId, String driverId) {
        Long consumed = redisTemplate.execute(
                CONSUME_OFFER_SCRIPT,
                List.of(OFFER_KEY_PREFIX + tripId),
                driverId
        );
        return consumed != null && consumed > 0;
    }

    public String getActiveOfferDriver(String tripId) {
        return redisTemplate.opsForValue().get(OFFER_KEY_PREFIX + tripId);
    }

    public void markDriverRejected(String tripId, String driverId) {
        String key = REJECTED_KEY_PREFIX + tripId;
        redisTemplate.opsForSet().add(key, driverId);
        redisTemplate.expire(key, Duration.ofMinutes(10));
    }

    public boolean isDriverRejected(String tripId, String driverId) {
        Boolean member = redisTemplate.opsForSet().isMember(REJECTED_KEY_PREFIX + tripId, driverId);
        return Boolean.TRUE.equals(member);
    }

    public void saveMatchContext(MatchContext context) {
        try {
            String json = objectMapper.writeValueAsString(context);
            redisTemplate.opsForValue().set(CONTEXT_KEY_PREFIX + context.getTripId(), json, Duration.ofMinutes(10));
        } catch (Exception ex) {
            log.warn("Failed to serialize MatchContext for trip {}: {}", context.getTripId(), ex.getMessage());
        }
    }

    public MatchContext getMatchContext(String tripId) {
        String json = redisTemplate.opsForValue().get(CONTEXT_KEY_PREFIX + tripId);
        if (json == null) return null;
        try {
            return objectMapper.readValue(json, MatchContext.class);
        } catch (Exception ex) {
            log.warn("Failed to deserialize MatchContext for trip {}: {}", tripId, ex.getMessage());
            return null;
        }
    }
}
