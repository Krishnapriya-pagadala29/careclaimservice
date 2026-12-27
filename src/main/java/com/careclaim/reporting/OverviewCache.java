package com.careclaim.reporting;

import java.time.Duration;
import java.util.Optional;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.data.redis.serializer.StringRedisSerializer;

class OverviewCache {
    private final RedisTemplate<String, OverviewController.Overview> cache;

    OverviewCache(RedisTemplate<String, OverviewController.Overview> cache) {
        this.cache = cache;
    }

    Optional<OverviewController.Overview> read(String key) {
        try {
            return Optional.ofNullable(cache.opsForValue().get(key));
        } catch (DataAccessException | SerializationException unavailable) {
            return Optional.empty();
        }
    }

    void write(String key, OverviewController.Overview overview) {
        try {
            cache.opsForValue().set(key, overview, Duration.ofSeconds(30));
        } catch (DataAccessException | SerializationException unavailable) {
            // Dashboard metrics can always be regenerated from PostgreSQL.
        }
    }
}

@Configuration
@ConditionalOnProperty(prefix = "careclaim.overview-cache", name = "enabled", havingValue = "true")
class OverviewCacheConfiguration {
    @Bean
    OverviewCache overviewCache(RedisConnectionFactory connection, ObjectMapper json) {
        var template = new RedisTemplate<String, OverviewController.Overview>();
        template.setConnectionFactory(connection);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new Jackson2JsonRedisSerializer<>(json, OverviewController.Overview.class));
        template.afterPropertiesSet();
        return new OverviewCache(template);
    }
}
