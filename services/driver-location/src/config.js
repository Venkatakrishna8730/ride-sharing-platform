module.exports = {
  port: parseInt(process.env.PORT || '8081', 10),
  grpcPort: parseInt(process.env.GRPC_PORT || '9081', 10),
  matchingGrpcUrl: process.env.MATCHING_GRPC_URL || 'localhost:9084',
  redis: {
    url: process.env.REDIS_URL || 'redis://localhost:6379',
    geoKey: 'drivers:available',
    presenceKeyPrefix: 'driver:presence:',
    metadataKeyPrefix: 'driver:meta:',
    presenceTtlSec: parseInt(process.env.PRESENCE_TTL_SEC || '10', 10)
  },
  kafka: {
    enabled: process.env.KAFKA_ENABLED !== 'false',
    brokers: (process.env.KAFKA_BROKERS || 'localhost:9092').split(',').map((b) => b.trim()),
    clientId: 'driver-location-service',
    locationTopic: process.env.KAFKA_DRIVER_LOCATION_TOPIC || 'driver.location'
  },
  jwtSecret: process.env.JWT_SECRET || 'dGhpcy1pcy1hLXNlY3VyZS0yNTYtYml0LXNlY3JldC1rZXktZm9yLXJpZGUtc2hhcmluZy1wbGF0Zm9ybQ==',
  heartbeatIntervalMs: parseInt(process.env.HEARTBEAT_INTERVAL_MS || '5000', 10)
};
