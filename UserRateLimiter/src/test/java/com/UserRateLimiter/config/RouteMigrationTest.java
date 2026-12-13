package com.UserRateLimiter.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionTemplate;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.repository.ApiRepository;
import com.UserRateLimiter.repository.RouteRepository;
import com.UserRateLimiter.service.GatewayRedis;

class RouteMigrationTest {

    private final ApiRepository keys = mock(ApiRepository.class);
    private final RouteRepository routes = mock(RouteRepository.class);
    private final GatewayRedis gateway = mock(GatewayRedis.class);
    private final RouteMigration migration = new RouteMigration(keys, routes, gateway, mock(TransactionTemplate.class));

    @Test
    void everyOldKeyBecomesARouteWithTheKeyAsItsPublicId() {
        ApiDefinition old = new ApiDefinition();
        old.setName("payments");
        old.setApiKey("old-key-123");
        old.setTargetUrl("https://pay.example.com");
        old.setCapacity(5);
        old.setRefillRate(2);
        when(keys.findByRouteIsNull()).thenReturn(List.of(old));

        migration.migrateLegacyKeys();

        ArgumentCaptor<Route> saved = ArgumentCaptor.forClass(Route.class);
        verify(routes).save(saved.capture());
        Route r = saved.getValue();
        // same id as the key => the gateway keeps using the same queue and token bucket
        assertThat(r.getPublicId()).isEqualTo("old-key-123");
        assertThat(r.getTargetUrl()).isEqualTo("https://pay.example.com");
        assertThat(r.getCapacity()).isEqualTo(5);
        assertThat(r.getRefillRate()).isEqualTo(2);
        assertThat(old.getRoute()).isSameAs(r);
        verify(keys).save(old);
    }

    @Test
    void keysThatAlreadyHaveARouteAreLeftAlone() {
        when(keys.findByRouteIsNull()).thenReturn(List.of());
        migration.migrateLegacyKeys();
        verify(routes, never()).save(any());
    }

    @Test
    void redisIsRebuiltFromTheDatabase() {
        Route r = new Route();
        r.setPublicId("r1");
        ApiDefinition k = new ApiDefinition();
        k.setApiKey("k1");
        k.setRoute(r);
        ApiDefinition orphan = new ApiDefinition();
        orphan.setApiKey("k2");
        when(routes.findAll()).thenReturn(List.of(r));
        when(keys.findAll()).thenReturn(List.of(k, orphan));

        migration.syncRedis();

        verify(gateway).writeRoute(r);
        verify(gateway).writeKey(k);
        verify(gateway, never()).writeKey(orphan);
    }
}
