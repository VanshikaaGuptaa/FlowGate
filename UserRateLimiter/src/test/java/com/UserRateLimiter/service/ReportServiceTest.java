package com.UserRateLimiter.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.error.ApiException;
import com.UserRateLimiter.repository.ApiRepository;

class ReportServiceTest {

    private RouteService routes;
    private ApiRepository keys;
    private Route route;
    private List<Map<String, String>> stored;
    private ReportService service;

    private static Map<String, String> row(String id, String status, String apiKey, String path, long created) {
        Map<String, String> m = new HashMap<>();
        m.put("requestId", id);
        m.put("status", status);
        m.put("apiKey", apiKey);
        m.put("path", path);
        m.put("method", "POST");
        m.put("createdAt", String.valueOf(created));
        m.put("attempts", "1");
        return m;
    }

    @BeforeEach
    void setUp() {
        routes = mock(RouteService.class);
        keys = mock(ApiRepository.class);
        route = mock(Route.class);
        when(route.getPublicId()).thenReturn("route-1");
        when(routes.findOwned("me@x.com", 1L)).thenReturn(route);
        when(routes.findOwned("other@x.com", 1L)).thenThrow(ApiException.notFound("Route not found."));

        ApiDefinition a = mock(ApiDefinition.class);
        when(a.getId()).thenReturn(10L);
        when(a.getApiKey()).thenReturn("key-a");
        when(a.getName()).thenReturn("checkout");
        ApiDefinition b = mock(ApiDefinition.class);
        when(b.getId()).thenReturn(11L);
        when(b.getApiKey()).thenReturn("key-b");
        when(b.getName()).thenReturn("refunds");
        when(keys.findByRoute(route)).thenReturn(List.of(a, b));

        stored = new ArrayList<>();
        // newest first, like the zset; fetch() honours the createdAt range like Redis would
        service = new ReportService(null, routes, keys) {
            @Override
            List<Map<String, String>> fetch(String publicId, long min, long max, int count) {
                return stored.stream()
                        .filter(r -> Long.parseLong(r.get("createdAt")) >= min && Long.parseLong(r.get("createdAt")) <= max)
                        .limit(count).toList();
            }
        };
        for (int i = 10; i >= 1; i--) {
            String key = i % 2 == 0 ? "key-a" : "key-b";
            String status = i % 5 == 0 ? "FAILED" : (i == 9 ? "RETRYING" : "DELIVERED");
            stored.add(row("id" + i, status, key, "/orders/" + i, 1_000L * i));
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> reqs(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("requests");
    }

    @Test
    void listsNewestFirstWithKeyNamesAndPaginates() {
        Map<String, Object> p1 = service.list("me@x.com", 1L, null, null, null, 4, null);
        assertThat(reqs(p1)).extracting(r -> r.get("requestId")).containsExactly("id10", "id9", "id8", "id7");
        assertThat(reqs(p1).get(0)).containsEntry("keyName", "checkout");
        assertThat(reqs(p1).get(1)).containsEntry("keyName", "refunds");
        assertThat(p1).containsEntry("hasMore", true);

        Map<String, Object> p2 = service.list("me@x.com", 1L, null, null, null, 4, (Long) p1.get("nextBefore"));
        assertThat(reqs(p2)).extracting(r -> r.get("requestId")).containsExactly("id6", "id5", "id4", "id3");
        Map<String, Object> p3 = service.list("me@x.com", 1L, null, null, null, 4, (Long) p2.get("nextBefore"));
        assertThat(reqs(p3)).extracting(r -> r.get("requestId")).containsExactly("id2", "id1");
        assertThat(p3).containsEntry("hasMore", false);
    }

    @Test
    void filtersByStatusKeyAndText() {
        assertThat(reqs(service.list("me@x.com", 1L, "FAILED", null, null, 50, null)))
                .extracting(r -> r.get("requestId")).containsExactly("id10", "id5");
        assertThat(reqs(service.list("me@x.com", 1L, "PENDING", null, null, 50, null)))
                .extracting(r -> r.get("requestId")).containsExactly("id9");
        assertThat(reqs(service.list("me@x.com", 1L, "failed,retrying", 11L, null, 50, null)))
                .extracting(r -> r.get("requestId")).containsExactly("id9", "id5");
        assertThat(reqs(service.list("me@x.com", 1L, null, null, "ORDERS/3", 50, null)))
                .extracting(r -> r.get("requestId")).containsExactly("id3");
        assertThat(reqs(service.list("me@x.com", 1L, null, null, "id7", 50, null)))
                .extracting(r -> r.get("requestId")).containsExactly("id7");
    }

    @Test
    void rejectsUnknownStatusAndKeysOfOtherRoutes() {
        assertThatThrownBy(() -> service.list("me@x.com", 1L, "NOPE", null, null, 50, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.list("me@x.com", 1L, null, 999L, null, 50, null))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void anotherUsersRouteIsNotFoundForEveryEndpoint() {
        assertThatThrownBy(() -> service.list("other@x.com", 1L, null, null, null, 50, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.summary("other@x.com", 1L, "24h")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.detail("other@x.com", 1L, "id1")).isInstanceOf(ApiException.class);
    }

    @Test
    void summaryRejectsAnUnknownWindow() {
        assertThatThrownBy(() -> service.summary("me@x.com", 1L, "3d")).isInstanceOf(ApiException.class);
    }

    @Test
    void deletedKeysAreStillListedUnderAPlaceholderName() {
        stored.add(0, row("id11", "DELIVERED", "key-gone", "/x", 11_000L));
        assertThat(reqs(service.list("me@x.com", 1L, null, null, null, 1, null)).get(0))
                .containsEntry("keyName", "(deleted key)");
    }
}
