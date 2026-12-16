package ru.library.config;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverConfigLoader;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "library.cassandra", name = "enabled", havingValue = "true")
class CassandraSessionConfiguration {
  @Bean(destroyMethod = "close")
  @Lazy
  CqlSession cassandraSession(
      @Value("${spring.cassandra.contact-points:localhost}") String contactPoints,
      @Value("${spring.cassandra.port:9042}") int port,
      @Value("${spring.cassandra.local-datacenter:datacenter1}") String localDatacenter,
      @Value("${spring.cassandra.request.timeout:8s}") Duration requestTimeout) {
    InetSocketAddress[] addresses =
        Arrays.stream(contactPoints.split(","))
            .map(String::trim)
            .filter(value -> !value.isEmpty())
            .map(host -> new InetSocketAddress(host, port))
            .toArray(InetSocketAddress[]::new);
    if (addresses.length == 0) {
      throw new IllegalArgumentException("spring.cassandra.contact-points must not be empty");
    }

    DriverConfigLoader configLoader =
        DriverConfigLoader.programmaticBuilder()
            .withDuration(DefaultDriverOption.REQUEST_TIMEOUT, requestTimeout)
            .build();
    return CqlSession.builder()
        .addContactPoints(Arrays.asList(addresses))
        .withLocalDatacenter(localDatacenter)
        .withConfigLoader(configLoader)
        .build();
  }
}
