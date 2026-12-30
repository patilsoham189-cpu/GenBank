package com.genbank.apnabank.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory rate limiter and brute-force lockout guard
 * with automatic pruning of expired entries to prevent unbounded memory growth.
 */
@Service
public class LoginAttemptService {

    public static final int MAX_LOGIN_ATTEMPTS = 5;
    public static final long LOGIN_LOCKOUT_SECONDS = 900; // 15 minutes

    public static final int MAX_OTP_IP_REQUESTS = 10;
    public static final long OTP_IP_WINDOW_SECONDS = 600; // 10 minutes

    private static final int MAX_TRACKED_KEYS = 10_000;

    private final Map<String, AttemptRecord> loginAttempts = new ConcurrentHashMap<>();
    private final Map<String, AttemptRecord> otpIpAttempts = new ConcurrentHashMap<>();

    public boolean isLoginBlocked(String key) {
        return isBlocked(loginAttempts, normalize(key), MAX_LOGIN_ATTEMPTS, LOGIN_LOCKOUT_SECONDS);
    }

    public void recordLoginFailure(String key) {
        recordHit(loginAttempts, normalize(key), LOGIN_LOCKOUT_SECONDS);
    }

    public void recordLoginSuccess(String key) {
        if (key != null) {
            loginAttempts.remove(normalize(key));
        }
    }

    public boolean allowOtpRequestForIp(String ip) {
        String key = normalize(ip);
        if (isBlocked(otpIpAttempts, key, MAX_OTP_IP_REQUESTS, OTP_IP_WINDOW_SECONDS)) {
            return false;
        }
        recordHit(otpIpAttempts, key, OTP_IP_WINDOW_SECONDS);
        return true;
    }

    private boolean isBlocked(Map<String, AttemptRecord> store, String key, int maxAttempts, long windowSeconds) {
        pruneIfOversized(store, windowSeconds);
        AttemptRecord record = store.get(key);
        if (record == null) {
            return false;
        }
        long now = Instant.now().getEpochSecond();
        synchronized (record) {
            if (now - record.windowStartSeconds >= windowSeconds) {
                store.remove(key, record);
                return false;
            }
            return record.count >= maxAttempts;
        }
    }

    private void recordHit(Map<String, AttemptRecord> store, String key, long windowSeconds) {
        pruneIfOversized(store, windowSeconds);
        long now = Instant.now().getEpochSecond();
        store.compute(key, (k, existing) -> {
            if (existing == null || now - existing.windowStartSeconds >= windowSeconds) {
                return new AttemptRecord(1, now);
            }
            synchronized (existing) {
                existing.count++;
                return existing;
            }
        });
    }

    private void pruneIfOversized(Map<String, AttemptRecord> store, long windowSeconds) {
        if (store.size() < MAX_TRACKED_KEYS) {
            return;
        }
        long now = Instant.now().getEpochSecond();
        Iterator<Map.Entry<String, AttemptRecord>> it = store.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, AttemptRecord> entry = it.next();
            AttemptRecord rec = entry.getValue();
            if (now - rec.windowStartSeconds >= windowSeconds) {
                it.remove();
            }
        }
    }

    private String normalize(String key) {
        return key == null ? "unknown" : key.trim().toLowerCase();
    }

    private static final class AttemptRecord {
        int count;
        final long windowStartSeconds;

        AttemptRecord(int count, long windowStartSeconds) {
            this.count = count;
            this.windowStartSeconds = windowStartSeconds;
        }
    }
}
