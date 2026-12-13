package com.UserRateLimiter.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.entity.User;
import com.UserRateLimiter.error.ApiException;
import com.UserRateLimiter.payload.KeyRequest;
import com.UserRateLimiter.payload.RouteRequest;
import com.UserRateLimiter.repository.ApiRepository;
import com.UserRateLimiter.repository.RouteRepository;
import com.UserRateLimiter.repository.UserRepository;

class RouteServiceTest {

    private RouteRepository routes;
    private ApiRepository keys;
    private UserRepository users;
    private GatewayRedis gateway;
    private RouteService service;
    private User alice;
    private User mallory;

    @BeforeEach
    void setUp() {
        routes = mock(RouteRepository.class);
        keys = mock(ApiRepository.class);
        users = mock(UserRepository.class);
        gateway = mock(GatewayRedis.class);
        service = new RouteService(routes, keys, users, gateway);
        alice = user("alice@example.com");
        mallory = user("mallory@example.com");
        when(users.findByEmail("alice@example.com")).thenReturn(Optional.of(alice));
        when(users.findByEmail("mallory@example.com")).thenReturn(Optional.of(mallory));
    }

    private static User user(String email) {
        User u = new User();
        u.setEmail(email);
        return u;
    }

    private static RouteRequest request(String name, String url, double capacity, double rate) {
        RouteRequest r = new RouteRequest();
        r.setName(name);
        r.setTargetUrl(url);
        r.setCapacity(capacity);
        r.setRefillRate(rate);
        return r;
    }

    private Route storedRoute(long id) {
        Route r = new Route();
        r.setId(id);
        r.setPublicId("route-" + id);
        r.setName("payments");
        r.setTargetUrl("https://pay.example.com");
        r.setCapacity(5);
        r.setRefillRate(5);
        r.setUser(alice);
        when(routes.findById(id)).thenReturn(Optional.of(r));
        return r;
    }

    @Test
    void createRouteSavesAndPublishesToRedis() {
        RouteRequest req = request(" payments ", " https://pay.example.com ", 5, 5);
        req.setMaxRetryAgeSeconds(600L);

        Route r = service.createRoute("alice@example.com", req);

        assertThat(r.getName()).isEqualTo("payments");
        assertThat(r.getTargetUrl()).isEqualTo("https://pay.example.com");
        assertThat(r.getPublicId()).isNotBlank();
        assertThat(r.getMaxQueuedPerKey()).isEqualTo(RouteService.DEFAULT_MAX_QUEUED_PER_KEY);
        assertThat(r.getUser()).isSameAs(alice);
        verify(routes).save(r);
        verify(gateway).writeRoute(r);
    }

    @Test
    void invalidRoutesAreRejectedBeforeAnythingIsSaved() {
        for (RouteRequest bad : List.of(
                request("", "https://x.com", 1, 1),
                request("n", "", 1, 1),
                request("n", "not a url", 1, 1),
                request("n", "ftp://x.com", 1, 1),
                request("n", "https://x.com", 0, 1),
                request("n", "https://x.com", 1, 0),
                request("n", "https://x.com", 1, -2))) {
            assertThatThrownBy(() -> service.createRoute("alice@example.com", bad))
                    .isInstanceOf(ApiException.class)
                    .extracting(e -> ((ApiException) e).status()).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        RouteRequest badCap = request("n", "https://x.com", 1, 1);
        badCap.setMaxQueuedPerKey(0);
        assertThatThrownBy(() -> service.createRoute("alice@example.com", badCap)).isInstanceOf(ApiException.class);
        verify(routes, never()).save(any());
        verify(gateway, never()).writeRoute(any());
    }

    @Test
    void updateChangesTheRouteAndRewritesRedis() {
        Route r = storedRoute(1);
        RouteRequest req = request("payments v2", "https://pay2.example.com", 10, 10);
        req.setMaxQueuedPerKey(50);

        service.updateRoute("alice@example.com", 1L, req);

        assertThat(r.getTargetUrl()).isEqualTo("https://pay2.example.com");
        assertThat(r.getRefillRate()).isEqualTo(10);
        assertThat(r.getMaxQueuedPerKey()).isEqualTo(50);
        verify(gateway).writeRoute(r);
    }

    @Test
    void otherUsersCannotSeeOrChangeARoute() {
        storedRoute(1);
        assertThatThrownBy(() -> service.updateRoute("mallory@example.com", 1L, request("x", "https://x.com", 1, 1)))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThatThrownBy(() -> service.createKey("mallory@example.com", 1L, new KeyRequest()))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.deleteRoute("mallory@example.com", 1L, true)).isInstanceOf(ApiException.class);
        verify(gateway, never()).writeRoute(any());
    }

    @Test
    void createKeyAttachesItToTheRouteAndPublishesIt() {
        Route r = storedRoute(1);
        KeyRequest req = new KeyRequest();
        req.setName("checkout service");
        req.setQueueCap(20);

        ApiDefinition k = service.createKey("alice@example.com", 1L, req);

        assertThat(k.getRoute()).isSameAs(r);
        assertThat(k.getApiKey()).hasSize(36);
        assertThat(k.getQueueCap()).isEqualTo(20);
        verify(keys).save(k);
        verify(gateway).writeKey(k);
    }

    @Test
    void keyNeedsAName() {
        storedRoute(1);
        assertThatThrownBy(() -> service.createKey("alice@example.com", 1L, new KeyRequest()))
                .isInstanceOf(ApiException.class);
        KeyRequest zero = new KeyRequest();
        zero.setName("k");
        zero.setQueueCap(0);
        assertThatThrownBy(() -> service.createKey("alice@example.com", 1L, zero)).isInstanceOf(ApiException.class);
    }

    @Test
    void deletingARouteWithKeysNeedsConfirmation() {
        Route r = storedRoute(1);
        ApiDefinition k = new ApiDefinition();
        k.setApiKey("key-1");
        when(keys.findByRoute(r)).thenReturn(List.of(k));

        assertThatThrownBy(() -> service.deleteRoute("alice@example.com", 1L, false))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).status()).isEqualTo(HttpStatus.CONFLICT);
        verify(routes, never()).delete(any());
        verify(gateway, never()).deleteRoute(any());

        service.deleteRoute("alice@example.com", 1L, true);
        verify(gateway).deleteKey("key-1");
        verify(keys).delete(k);
        verify(gateway).deleteRoute("route-1");
        verify(routes).delete(r);
    }

    @Test
    void deletingAnEmptyRouteNeedsNoConfirmation() {
        Route r = storedRoute(1);
        when(keys.findByRoute(r)).thenReturn(List.of());
        service.deleteRoute("alice@example.com", 1L, false);
        verify(gateway).deleteRoute("route-1");
        verify(routes).delete(r);
    }

    @Test
    void deletingAKeyRemovesItFromRedisButLeavesTheRoute() {
        ApiDefinition k = new ApiDefinition();
        k.setApiKey("key-1");
        k.setUser(alice);
        when(keys.findById(7L)).thenReturn(Optional.of(k));

        service.deleteKey("alice@example.com", 7L);

        verify(gateway).deleteKey("key-1");
        verify(keys).delete(k);
        verify(gateway, never()).deleteRoute(any());
    }

    @Test
    void otherUsersCannotDeleteMyKey() {
        ApiDefinition k = new ApiDefinition();
        k.setApiKey("key-1");
        k.setUser(alice);
        when(keys.findById(7L)).thenReturn(Optional.of(k));
        assertThatThrownBy(() -> service.deleteKey("mallory@example.com", 7L)).isInstanceOf(ApiException.class);
        verify(gateway, never()).deleteKey(any());
    }

    @Test
    void routeListShowsKeysDepthsAndPausedStatus() {
        Route r = storedRoute(1);
        r.setMaxQueuedPerKey(40);
        when(routes.findByUser(alice)).thenReturn(List.of(r));
        ApiDefinition k = new ApiDefinition();
        k.setId(9L);
        k.setName("k");
        k.setApiKey("key-1");
        when(keys.findByRoute(r)).thenReturn(List.of(k));
        when(gateway.depth("route_depth:route-1")).thenReturn(12L);
        when(gateway.depth("queue_depth:key-1")).thenReturn(7L);
        when(gateway.circuitOpen(any(), org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);

        var list = service.listRoutes("alice@example.com");

        assertThat(list).hasSize(1);
        assertThat(list.get(0)).containsEntry("queueDepth", 12L).containsEntry("status", "PAUSED")
                .containsEntry("routeId", "route-1");
        @SuppressWarnings("unchecked")
        var keyViews = (List<java.util.Map<String, Object>>) list.get(0).get("keys");
        assertThat(keyViews.get(0)).containsEntry("queueDepth", 7L).containsEntry("effectiveQueueCap", 40);
    }
}
