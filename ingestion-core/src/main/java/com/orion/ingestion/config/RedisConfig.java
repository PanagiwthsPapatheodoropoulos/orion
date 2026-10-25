package com.orion.ingestion.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import java.time.Duration;

@Configuration
public class RedisConfig {

    @Value("${spring.data.redis.host:localhost}") private String redisHost;
    @Value("${spring.data.redis.port:6379}") private int redisPort;
    @Value("${spring.data.redis.password:}") private String redisPassword;
    @Value("${spring.data.redis.sentinel.master:}") private String sentinelMaster;
    @Value("${spring.data.redis.sentinel.nodes:}") private String sentinelNodes;
    @Value("${spring.data.redis.timeout:2000ms}") private Duration timeout;

    @Bean
    public RedisConnectionFactory redisConnectionFactory() {
        if (sentinelMaster != null && !sentinelMaster.isBlank()) {
            RedisSentinelConfiguration cfg = new RedisSentinelConfiguration();
            cfg.setMaster(sentinelMaster);
            for (String node : sentinelNodes.split(",")) {
                String[] parts = node.trim().split(":");
                cfg.sentinel(parts[0], Integer.parseInt(parts[1]));
            }
            if (!redisPassword.isBlank()) cfg.setPassword(redisPassword);
            return new LettuceConnectionFactory(cfg, clientConfig());
        }
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(redisHost, redisPort);
        if (!redisPassword.isBlank()) cfg.setPassword(redisPassword);
        return new LettuceConnectionFactory(cfg, clientConfig());
    }

    /** A custom factory ignores spring.data.redis.timeout, so without this a dead Redis blocks threads for 60 s. */
    private LettuceClientConfiguration clientConfig() {
        return LettuceClientConfiguration.builder()
                .commandTimeout(timeout).build();
    }

    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }
}
