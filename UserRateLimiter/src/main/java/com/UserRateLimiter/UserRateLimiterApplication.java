package com.UserRateLimiter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class UserRateLimiterApplication {

	public static void main(String[] args) {
		SpringApplication.run(UserRateLimiterApplication.class, args);
	}

}
