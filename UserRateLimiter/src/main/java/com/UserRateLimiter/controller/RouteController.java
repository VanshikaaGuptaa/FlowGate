package com.UserRateLimiter.controller;

import java.util.List;
import java.util.Map;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.payload.KeyRequest;
import com.UserRateLimiter.payload.RouteRequest;
import com.UserRateLimiter.service.RouteService;

/**
 * Routes (one target URL + one shared rate limit) and the API keys under them.
 * <pre>
 *   GET    /routes                      routes with their keys and live queue numbers
 *   POST   /routes                      create a route
 *   PUT    /routes/{id}                 change name / target / rate / caps (applies live)
 *   DELETE /routes/{id}[?deleteKeys=true]
 *   POST   /routes/{id}/keys            create an API key under the route
 *   DELETE /routes/{id}/keys/{keyId}
 * </pre>
 */
@RestController
@RequestMapping("/routes")
public class RouteController {

    private final RouteService routeService;

    public RouteController(RouteService routeService) {
        this.routeService = routeService;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return routeService.listRoutes(email());
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody RouteRequest req) {
        Route r = routeService.createRoute(email(), req);
        return routeService.listRoutes(email()).stream()
                .filter(m -> r.getId().equals(m.get("id"))).findFirst().orElseThrow();
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable Long id, @RequestBody RouteRequest req) {
        routeService.updateRoute(email(), id, req);
        return routeService.listRoutes(email()).stream()
                .filter(m -> id.equals(m.get("id"))).findFirst().orElseThrow();
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id, @RequestParam(defaultValue = "false") boolean deleteKeys) {
        routeService.deleteRoute(email(), id, deleteKeys);
    }

    @PostMapping("/{id}/keys")
    public Map<String, Object> createKey(@PathVariable Long id, @RequestBody KeyRequest req) {
        ApiDefinition k = routeService.createKey(email(), id, req);
        return routeService.keyView(k, k.getRoute());
    }

    @DeleteMapping("/{id}/keys/{keyId}")
    public void deleteKey(@PathVariable Long id, @PathVariable Long keyId) {
        routeService.deleteKey(email(), keyId);
    }

    private static String email() {
        return (String) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
    }
}
