const { Kafka } = require('kafkajs');
const config = require('./config');
const redisStore = require('./redisStore');
const wsServer = require('./wsServer');

const TRIP_EVENT_TYPES = Object.freeze({
  TRIP_REQUESTED: 'TRIP_REQUESTED',
  TRIP_MATCHING_STARTED: 'TRIP_MATCHING_STARTED',
  DRIVER_ASSIGNED: 'DRIVER_ASSIGNED',
  TRIP_ARRIVING: 'TRIP_ARRIVING',
  TRIP_STARTED: 'TRIP_STARTED',
  TRIP_COMPLETED: 'TRIP_COMPLETED',
  TRIP_CANCELLED: 'TRIP_CANCELLED',
  NO_DRIVERS_AVAILABLE: 'NO_DRIVERS_AVAILABLE'
});

const PUSHABLE_EVENT_TYPES = new Set([
  TRIP_EVENT_TYPES.DRIVER_ASSIGNED,
  TRIP_EVENT_TYPES.TRIP_ARRIVING,
  TRIP_EVENT_TYPES.TRIP_STARTED,
  TRIP_EVENT_TYPES.TRIP_COMPLETED,
  TRIP_EVENT_TYPES.TRIP_CANCELLED,
  TRIP_EVENT_TYPES.NO_DRIVERS_AVAILABLE
]);

class RideEventsConsumer {
  constructor() {
    this.kafka = new Kafka({
      clientId: config.kafka.clientId,
      brokers: config.kafka.brokers,
      retry: { retries: 8 }
    });
    this.consumer = null;
    this.running = false;
    this.restarting = false;
  }

  async ensureTopicExists() {
    const admin = this.kafka.admin();
    try {
      await admin.connect();
      await admin.createTopics({
        waitForLeaders: true,
        topics: [
          {
            topic: config.kafka.rideEventsTopic,
            numPartitions: 3,
            replicationFactor: 1
          }
        ]
      });
    } catch (err) {
      // Ignore TopicExists / non-fatal metadata errors; consumer retry handles transient broker startup
      console.debug('[Kafka Admin] createTopics note:', err.message);
    } finally {
      await admin.disconnect().catch(() => {});
    }
  }

  scheduleRestart(delayMs = 5000) {
    if (this.restarting) return;
    this.restarting = true;
    this.running = false;
    setTimeout(async () => {
      this.restarting = false;
      if (this.consumer) {
        await this.consumer.disconnect().catch(() => {});
      }
      this.start();
    }, delayMs);
  }

  async start() {
    try {
      await this.ensureTopicExists();

      this.consumer = this.kafka.consumer({ groupId: config.kafka.groupId });
      this.consumer.on(this.consumer.events.CRASH, (event) => {
        console.error('[Kafka Consumer] CRASH detected, scheduling restart:', event.payload?.error?.message);
        this.scheduleRestart(3000);
      });

      await this.consumer.connect();
      await this.consumer.subscribe({ topic: config.kafka.rideEventsTopic, fromBeginning: false });
      this.running = true;

      await this.consumer.run({
        eachMessage: async ({ message }) => {
          if (!message.value) return;
          try {
            const event = JSON.parse(message.value.toString());
            await this.handleEvent(event);
          } catch (err) {
            console.warn('[Kafka Consumer] Failed to process message:', err.message);
          }
        }
      });

      console.log(`[Kafka Consumer] Subscribed to ${config.kafka.rideEventsTopic} (group=${config.kafka.groupId})`);
    } catch (err) {
      console.warn('[Kafka Consumer] Connection failed (will retry in 5s):', err.message);
      this.scheduleRestart(5000);
    }
  }

  async handleEvent(event) {
    // Cache tripId -> riderId for live Redis Pub/Sub location routing
    if (event.tripId && event.riderId) {
      await redisStore.setTripRider(event.tripId, event.riderId);
    }

    const isNew = await redisStore.markEventProcessedIfNew(event.eventId);
    if (!isNew) {
      return;
    }

    if (!PUSHABLE_EVENT_TYPES.has(event.eventType)) {
      return;
    }

    const notification = {
      type: event.eventType,
      eventId: event.eventId,
      tripId: event.tripId,
      riderId: event.riderId,
      driverId: event.driverId || null,
      status: event.status,
      fareEstimate: event.fareEstimate || null,
      currency: event.currency || 'USD',
      etaMinutes: event.etaMinutes || null,
      occurredAt: event.occurredAt
    };

    if (event.riderId) {
      const pushed = await wsServer.pushToUser(event.riderId, notification);
      console.log(`[Kafka Consumer] Event ${event.eventType} for trip ${event.tripId} -> rider ${event.riderId} pushed=${pushed}`);
    }

    if (event.driverId && event.eventType !== TRIP_EVENT_TYPES.DRIVER_ASSIGNED) {
      await wsServer.pushToUser(event.driverId, notification);
    }
  }

  async stop() {
    this.running = false;
    if (this.consumer) {
      await this.consumer.disconnect().catch(() => {});
    }
  }
}

module.exports = new RideEventsConsumer();
