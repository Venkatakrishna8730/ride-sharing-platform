const Redis = require('ioredis');
const config = require('./config');

class NotificationRedisStore {
  constructor() {
    this.client = new Redis(config.redis.url, {
      maxRetriesPerRequest: 3,
      retryStrategy(times) {
        return Math.min(times * 100, 3000);
      }
    });

    this.client.on('error', (err) => {
      console.error('[Redis Store Error]', err.message);
    });
  }

  async registerConnection(userId) {
    await this.client.set(
      `${config.redis.connKeyPrefix}${userId}`,
      config.instanceId,
      'EX',
      config.redis.connTtlSec
    );
  }

  async refreshConnection(userId) {
    await this.client.expire(`${config.redis.connKeyPrefix}${userId}`, config.redis.connTtlSec);
  }

  async removeConnection(userId) {
    await this.client.del(`${config.redis.connKeyPrefix}${userId}`);
  }

  async isUserConnected(userId) {
    const val = await this.client.get(`${config.redis.connKeyPrefix}${userId}`);
    return val !== null;
  }

  async markEventProcessedIfNew(eventId) {
    if (!eventId) return true;
    const res = await this.client.set(`notif:dedup:${eventId}`, '1', 'EX', 3600, 'NX');
    return res === 'OK';
  }

  async setTripRider(tripId, riderId) {
    if (!tripId || !riderId) return;
    await this.client.set(`trip:rider:${tripId}`, riderId, 'EX', 7200);
  }

  async getTripRider(tripId) {
    if (!tripId) return null;
    return this.client.get(`trip:rider:${tripId}`);
  }

  async healthCheck() {
    const reply = await this.client.ping();
    return reply === 'PONG';
  }

  async disconnect() {
    await this.client.quit();
  }
}

module.exports = new NotificationRedisStore();
