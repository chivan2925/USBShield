package com.group.usbshield.server.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SchedulingConfig {
    @Bean
    Clock serverClock() {
        return Clock.systemUTC();
    }
}
