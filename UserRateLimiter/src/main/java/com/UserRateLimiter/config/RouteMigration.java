package com.UserRateLimiter.config;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.repository.ApiRepository;
import com.UserRateLimiter.repository.RouteRepository;
import com.UserRateLimiter.service.GatewayRedis;

/**
 * On startup:
 * <ol>
 *   <li>Every API key created before routes existed gets a route of its own. The route's public id
 *       is the key itself, so the key's queue, token bucket and counters in the gateway carry on
 *       unchanged ("limit id" stays the same).</li>
 *   <li>Routes and keys are (re)written to Redis from the database, which is the source of truth.
 *       This also repairs Redis after a flush.</li>
 * </ol>
 */
@Component
public class RouteMigration implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RouteMigration.class);

    private final ApiRepository keys;
    private final RouteRepository routes;
    private final GatewayRedis gateway;
    private final TransactionTemplate tx;

    public RouteMigration(ApiRepository keys, RouteRepository routes, GatewayRedis gateway, TransactionTemplate tx) {
        this.keys = keys;
        this.routes = routes;
        this.gateway = gateway;
        this.tx = tx;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            tx.executeWithoutResult(status -> {
                migrateLegacyKeys();
                syncRedis();
            });
        } catch (Exception e) {
            // Do not stop the management API from starting; the dashboard still works on what exists.
            log.error("Route migration / Redis sync failed: {}", e.toString(), e);
        }
    }

    void migrateLegacyKeys() {
        List<ApiDefinition> legacy = keys.findByRouteIsNull();
        for (ApiDefinition k : legacy) {
            Route r = new Route();
            r.setPublicId(k.getApiKey());
            r.setName(k.getName());
            r.setTargetUrl(k.getTargetUrl() == null ? "" : k.getTargetUrl());
            r.setCapacity(k.getCapacity());
            r.setRefillRate(k.getRefillRate());
            r.setUser(k.getUser());
            routes.save(r);
            k.setRoute(r);
            keys.save(k);
        }
        if (!legacy.isEmpty()) {
            log.info("Migrated {} existing API key(s) to routes of their own", legacy.size());
        }
    }

    void syncRedis() {
        List<Route> all = routes.findAll();
        all.forEach(gateway::writeRoute);
        keys.findAll().stream().filter(k -> k.getRoute() != null).forEach(gateway::writeKey);
        log.info("Synced {} route(s) to Redis", all.size());
    }
}
