const Redis = require('ioredis');
const config = require('./config');
const redisStore = require('./redisStore');
const wsServer = require('./wsServer');

class TripLocationPubSubSubscriber {
  constructor() {
    this.subscriber = null;
  }

  async start() {
    this.subscriber = new Redis(config.redis.url, {
      maxRetriesPerRequest: null,
      retryStrategy(times) {
        return Math.min(times * 200, 3000);
      }
    });

    this.subscriber.on('error', (err) => {
      console.error('[Redis PubSub Error]', err.message);
    });

    // Steps 21-22: Subscribe to trip:{id}:location channels and push live position to rider WS
    await this.subscriber.psubscribe('trip:*:location');
    console.log('[Redis PubSub] Subscribed to pattern trip:*:location');

    this.subscriber.on('pmessage', async (_pattern, channel, message) => {
      try {
        const parts = channel.split(':');
        if (parts.length !== 3) return;
        const tripId = parts[1];

        const riderId = await redisStore.getTripRider(tripId);
        if (!riderId) return;

        const payload = JSON.parse(message);
        await wsServer.pushToUser(riderId, payload);
      } catch (err) {
        console.warn('[Redis PubSub Handler Error]', err.message);
      }
    });
  }

  async stop() {
    if (this.subscriber) {
      await this.subscriber.punsubscribe('trip:*:location').catch(() => {});
      await this.subscriber.quit().catch(() => {});
    }
  }
}

module.exports = new TripLocationPubSubSubscriber();
