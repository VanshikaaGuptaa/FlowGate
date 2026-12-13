package com.UserRateLimiter.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.entity.User;
import com.UserRateLimiter.payload.KeyRequest;
import com.UserRateLimiter.payload.RouteRequest;
import com.UserRateLimiter.repository.ApiRepository;
import com.UserRateLimiter.repository.UserRepository;

/**
 * The original "one API = one key + one limit" operations, kept so existing clients and scripts
 * keep working. Each API created here is a route with a single key; new code should use
 * {@link RouteService}.
 */
@Service
public class ApiService {

    private final ApiRepository apiRepo;
    private final UserRepository userRepo;
    private final RouteService routeService;
    private final GatewayRedis gateway;

    public ApiService(ApiRepository apiRepo, UserRepository userRepo, RouteService routeService,
            GatewayRedis gateway) {
        this.apiRepo = apiRepo;
        this.userRepo = userRepo;
        this.routeService = routeService;
        this.gateway = gateway;
    }

    public ApiDefinition createApi(String email, String name, String targetUrl, double capacity, double refillRate) {
        RouteRequest rr = new RouteRequest();
        rr.setName(name);
        rr.setTargetUrl(targetUrl);
        rr.setCapacity(capacity);
        rr.setRefillRate(refillRate);
        Route route = routeService.createRoute(email, rr);
        KeyRequest kr = new KeyRequest();
        kr.setName(name);
        return routeService.createKey(email, route.getId(), kr);
    }

    public List<ApiDefinition> listApis(String email) {
        User user = userRepo.findByEmail(email).orElseThrow();
        return apiRepo.findByUser(user);
    }

    public boolean isApiActive(String apiKey) {
        return gateway.keyExists(apiKey);
    }

    public boolean isRateLimited(String apiKey) {
        return gateway.isRateLimited(apiKey);
    }

    public void deleteApi(String email, Long id) {
        routeService.deleteKey(email, id);
    }
}
