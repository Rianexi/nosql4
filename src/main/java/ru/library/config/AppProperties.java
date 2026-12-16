package ru.library.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "library")
public record AppProperties(Kv kv, Cache cache, boolean demoData, Etcd etcd, Cassandra cassandra) {
  public record Kv(String keyPrefix, long draftTtlSeconds) {}

  public record Cache(long userSettingsTtlSeconds, long userSettingsMaxSize) {}

  public record Etcd(String endpoint) {}

  public record Cassandra(
      boolean enabled,
      String keyspace,
      String datacenter,
      int bucketHours,
      int defaultPageSize,
      int maxPageSize) {}
}
