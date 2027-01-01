package dev.normalbias.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.time.Duration;

/** Remote media is opt-in (normalbias.storage.mode=b2); credentials come from the environment, never from the repository. */
@Configuration
@ConditionalOnProperty(name = "normalbias.storage.mode", havingValue = "b2")
class RemoteMediaConfiguration {
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(RemoteMedia.class)
    RemoteMedia remoteMedia(@Value("${normalbias.storage.b2.endpoint}") String endpoint,
                            @Value("${normalbias.storage.b2.region}") String region,
                            @Value("${normalbias.storage.b2.bucket}") String bucket,
                            @Value("${normalbias.storage.b2.key-id}") String keyId,
                            @Value("${normalbias.storage.b2.application-key}") String applicationKey,
                            @Value("${normalbias.storage.b2.prefix:audio/}") String prefix,
                            @Value("${normalbias.storage.b2.timeout-seconds:120}") long timeoutSeconds) {
        return new S3RemoteMedia(URI.create(endpoint), region, bucket, keyId, applicationKey, prefix, Duration.ofSeconds(timeoutSeconds));
    }
}
