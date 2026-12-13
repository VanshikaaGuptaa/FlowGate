package com.UserRateLimiter.controller;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.security.core.context.SecurityContextHolder;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.service.ApiService;
import com.UserRateLimiter.payload.CreateApiRequest;

@RestController
@RequestMapping("/apis")
public class ApiController {

    private final ApiService apiService;

    public ApiController(ApiService apiService) {
        this.apiService = apiService;
    }

    /** Legacy: creates a route with a single key. Prefer POST /routes. */
    @PostMapping
    public Map<String, Object> create(@RequestBody CreateApiRequest req) {

        String email = (String) SecurityContextHolder
                .getContext()
                .getAuthentication()
                .getPrincipal();

        ApiDefinition api = apiService.createApi(
                email,
                req.getName(),
                req.getTargetUrl(),
                req.getCapacity(),
                req.getRefillRate());
        return Map.of("id", api.getId(), "name", api.getName(), "apiKey", api.getApiKey());
    }

    @GetMapping
    public List<Map<String, Object>> list() {

        String email = (String) SecurityContextHolder
                .getContext()
                .getAuthentication()
                .getPrincipal();

        return apiService.listApis(email).stream().<Map<String, Object>>map(api -> {

            boolean active = apiService.isApiActive(api.getApiKey());
            boolean rateLimited = apiService.isRateLimited(api.getApiKey());

            String status;
            if (!active) {
                status = "INACTIVE";
            } else if (rateLimited) {
                status = "RATE_LIMITED";
            } else {
                status = "ACTIVE";
            }

            // the route owns target and rate; the key's own columns are legacy
            var route = api.getRoute();
            String target = route != null ? route.getTargetUrl() : api.getTargetUrl();
            return Map.<String, Object>of(
                    "id", api.getId(),
                    "name", api.getName(),
                    "targetUrl", target != null ? target : "",
                    "apiKey", api.getApiKey(),
                    "capacity", route != null ? route.getCapacity() : api.getCapacity(),
                    "refillRate", route != null ? route.getRefillRate() : api.getRefillRate(),
                    "status", status);
        }).toList();
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id) {
        String email = (String) SecurityContextHolder
                .getContext()
                .getAuthentication()
                .getPrincipal();

        apiService.deleteApi(email, id);
    }
}
