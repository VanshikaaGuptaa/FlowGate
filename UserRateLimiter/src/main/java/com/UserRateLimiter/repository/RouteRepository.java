package com.UserRateLimiter.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.entity.User;

public interface RouteRepository extends JpaRepository<Route, Long> {
    List<Route> findByUser(User user);
}
