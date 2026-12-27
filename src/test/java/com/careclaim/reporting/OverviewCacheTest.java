package com.careclaim.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class OverviewCacheTest {
    @Test
    @SuppressWarnings("unchecked")
    void storesTypedSummaryWithBoundedLifetimeAndFallsBackWhenRedisIsUnavailable() {
        RedisTemplate<String, OverviewController.Overview> template = mock(RedisTemplate.class);
        ValueOperations<String, OverviewController.Overview> values = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(values);
        var cache = new OverviewCache(template);
        var summary = new OverviewController.Overview(Map.of("Claims", 1L), List.of(), List.of(), List.of(), BigDecimal.ZERO);
        cache.write("scoped-key", summary);
        verify(values).set("scoped-key", summary, Duration.ofSeconds(30));

        when(values.get("scoped-key")).thenThrow(new RedisConnectionFailureException("unavailable"));
        assertThat(cache.read("scoped-key")).isEmpty();
    }
}
