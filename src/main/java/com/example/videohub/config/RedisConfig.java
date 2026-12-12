package com.example.videohub.config;

import com.example.videohub.service.CategoryService;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
@EnableConfigurationProperties(CategoryCacheProperties.class)
public class RedisConfig {
    public static final String CATEGORY_INVALIDATE_CHANNEL = "category:invalidate";

    /** 发布订阅让每个应用实例都执行失效动作；共享 Redis 下属于二次保险，也便于以后加入本地 L1 缓存。 */
    @Bean
    public RedisMessageListenerContainer categoryInvalidationContainer(
            RedisConnectionFactory connectionFactory, CategoryService categoryService) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener((message, pattern) -> categoryService.evictTreeCache(),
                new ChannelTopic(CATEGORY_INVALIDATE_CHANNEL));
        return container;
    }
}
