module.exports = {
  port: parseInt(process.env.PORT || '8087', 10),
  instanceId: process.env.HOSTNAME || `notif-${process.pid}`,
  redis: {
    url: process.env.REDIS_URL || 'redis://localhost:6379',
    connKeyPrefix: 'conn:',
    connTtlSec: parseInt(process.env.CONN_TTL_SEC || '60', 10)
  },
  kafka: {
    brokers: (process.env.KAFKA_BROKERS || 'localhost:9092').split(',').map((b) => b.trim()),
    clientId: 'notification-service',
    groupId: process.env.KAFKA_GROUP_ID || 'notification-service',
    rideEventsTopic: process.env.KAFKA_RIDE_EVENTS_TOPIC || 'ride.events'
  },
  jwtSecret: process.env.JWT_SECRET || 'dGhpcy1pcy1hLXNlY3VyZS0yNTYtYml0LXNlY3JldC1rZXktZm9yLXJpZGUtc2hhcmluZy1wbGF0Zm9ybQ==',
  heartbeatIntervalMs: parseInt(process.env.HEARTBEAT_INTERVAL_MS || '20000', 10)
};
