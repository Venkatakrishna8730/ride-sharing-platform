const { Kafka } = require('kafkajs');
const config = require('./config');

class DriverLocationKafkaProducer {
  constructor() {
    this.connected = false;
    this.producer = null;
    if (config.kafka.enabled) {
      const kafka = new Kafka({
        clientId: config.kafka.clientId,
        brokers: config.kafka.brokers,
        retry: {
          retries: 3
        }
      });
      this.producer = kafka.producer();
    }
  }

  async connect() {
    if (!this.producer) return;
    try {
      await this.producer.connect();
      this.connected = true;
      console.log('[Kafka Producer] Connected to', config.kafka.brokers.join(','));
    } catch (err) {
      console.warn('[Kafka Producer] Initial connection failed (will retry lazily):', err.message);
    }
  }

  async publishLocation(event) {
    if (!this.producer) return;
    if (!this.connected) {
      try {
        await this.producer.connect();
        this.connected = true;
      } catch (_) {
        return;
      }
    }

    try {
      await this.producer.send({
        topic: config.kafka.locationTopic,
        messages: [
          {
            key: String(event.driverId),
            value: JSON.stringify(event)
          }
        ]
      });
    } catch (err) {
      console.warn('[Kafka Producer] Failed to publish driver.location:', err.message);
    }
  }

  async disconnect() {
    if (this.producer && this.connected) {
      await this.producer.disconnect().catch(() => {});
      this.connected = false;
    }
  }
}

module.exports = new DriverLocationKafkaProducer();
