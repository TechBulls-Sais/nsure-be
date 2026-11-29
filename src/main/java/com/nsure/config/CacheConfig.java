package com.nsure.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.support.NoOpCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * In-process read caches (Caffeine) for the read-mostly lookups named in {@link Caches}. Each cache is bounded in
 * size and its entries expire {@code nsure.cache.ttl-minutes} after they were loaded; writes evict at once
 * ({@link CacheEvictionListener}). {@code nsure.cache.enabled=false} turns every cache off (each read goes to the
 * database), for example while diagnosing a stale-data report.
 */
@Configuration
@EnableCaching
public class CacheConfig {

    @Bean
    public CacheManager cacheManager(@Value("${nsure.cache.enabled:true}") boolean enabled,
            @Value("${nsure.cache.ttl-minutes:10}") long ttlMinutes,
            @Value("${nsure.cache.max-entries:200}") long maxEntries) {
        if (!enabled) {
            return new NoOpCacheManager();
        }
        CaffeineCacheManager manager = new CaffeineCacheManager();
        manager.setCaffeine(Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(Math.max(1, ttlMinutes)))
                .maximumSize(Math.max(1, maxEntries))
                .recordStats());
        // A fixed set of caches: a name that is not in Caches is a programming error, not a new cache.
        manager.setCacheNames(Caches.ALL);
        manager.setAllowNullValues(false);
        return manager;
    }
}
