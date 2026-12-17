const Redis = require('ioredis');
const config = require('./config');

class LocationRepository {
  constructor() {
    this.client = new Redis(config.redis.url, {
      maxRetriesPerRequest: 3,
      retryStrategy(times) {
        return Math.min(times * 100, 3000);
      }
    });

    this.client.on('error', (err) => {
      console.error('[Redis Error]', err.message);
    });

    this.client.on('connect', () => {
      console.log('[Redis] Connected successfully to', config.redis.url);
    });
  }

  activeTripKey(driverId) {
    return `driver:active_trip:${driverId}`;
  }

  /**
   * High-throughput atomic ingestion using Redis pipelines.
   * Updates GEO coordinates, sets presence key with TTL, and stores telemetry metadata.
   */
  async updateDriverLocation(driverId, lon, lat, bearing = 0, speed = 0, explicitStatus = null, explicitTripId = null) {
    const presenceKey = `${config.redis.presenceKeyPrefix}${driverId}`;
    const metaKey = `${config.redis.metadataKeyPrefix}${driverId}`;

    // Preserve ON_TRIP status whenever an active trip is associated
    const storedTripId = explicitTripId || await this.client.get(this.activeTripKey(driverId));
    const effectiveStatus = storedTripId ? 'ON_TRIP' : (explicitStatus || 'AVAILABLE');

    const pipeline = this.client.pipeline();
    pipeline.geoadd(config.redis.geoKey, lon, lat, driverId);
    pipeline.set(presenceKey, '1', 'EX', config.redis.presenceTtlSec);
    pipeline.set(
      metaKey,
      JSON.stringify({
        bearing: parseFloat(bearing) || 0,
        speed: parseFloat(speed) || 0,
        status: effectiveStatus,
        activeTripId: storedTripId || null,
        updatedAt: Date.now()
      }),
      'EX',
      config.redis.presenceTtlSec
    );

    await pipeline.exec();
    return { status: effectiveStatus, activeTripId: storedTripId || null };
  }

  /**
   * Updates driver status (e.g. ON_TRIP or AVAILABLE) and active trip association.
   */
  async setDriverStatus(driverId, status, activeTripId = '') {
    const metaKey = `${config.redis.metadataKeyPrefix}${driverId}`;
    const rawMeta = await this.client.get(metaKey);
    let meta = {};
    if (rawMeta) {
      try {
        meta = JSON.parse(rawMeta);
      } catch (_) {}
    }

    const effectiveStatus = status || 'AVAILABLE';
    const tripIdVal = effectiveStatus === 'AVAILABLE' ? null : (activeTripId || meta.activeTripId || null);

    meta.status = effectiveStatus;
    meta.activeTripId = tripIdVal;
    meta.updatedAt = Date.now();

    const pipeline = this.client.pipeline();
    pipeline.set(metaKey, JSON.stringify(meta), 'EX', config.redis.presenceTtlSec);
    if (tripIdVal) {
      pipeline.set(this.activeTripKey(driverId), tripIdVal, 'EX', 7200);
    } else {
      pipeline.del(this.activeTripKey(driverId));
      pipeline.del(`claim:driver:${driverId}`);
    }
    await pipeline.exec();
    return true;
  }

  /**
   * Publishes live driver coordinates to trip:{id}:location Redis Pub/Sub channel.
   */
  async publishTripLocation(tripId, payload) {
    if (!tripId) return;
    await this.client.publish(`trip:${tripId}:location`, JSON.stringify(payload));
  }

  /**
   * Geospatial search with TTL presence verification and automatic lazy eviction of dead drivers.
   */
  async getNearbyDrivers(lon, lat, radiusKm = 5, limit = 20, onlyAvailable = false) {
    const fetchLimit = onlyAvailable ? Math.max(limit * 3, 50) : limit;
    const rawResults = await this.client.geosearch(
      config.redis.geoKey,
      'FROMLONLAT',
      lon,
      lat,
      'BYRADIUS',
      radiusKm,
      'km',
      'WITHDIST',
      'WITHCOORD',
      'COUNT',
      fetchLimit,
      'ASC'
    );

    if (!rawResults || rawResults.length === 0) {
      return [];
    }

    const driverIds = rawResults.map((r) => r[0]);
    const presenceKeys = driverIds.map((id) => `${config.redis.presenceKeyPrefix}${id}`);
    const metaKeys = driverIds.map((id) => `${config.redis.metadataKeyPrefix}${id}`);

    const [presenceFlags, metadataList] = await Promise.all([
      this.client.mget(presenceKeys),
      this.client.mget(metaKeys)
    ]);

    const activeDrivers = [];
    const staleDriverIds = [];

    for (let i = 0; i < rawResults.length; i++) {
      const [driverId, distStr, [driverLon, driverLat]] = rawResults[i];
      const isPresent = presenceFlags[i] !== null;

      if (isPresent) {
        let meta = {};
        if (metadataList[i]) {
          try {
            meta = JSON.parse(metadataList[i]);
          } catch (_) {}
        }

        const driverStatus = meta.status || 'AVAILABLE';
        if (onlyAvailable && (driverStatus !== 'AVAILABLE' || meta.activeTripId)) {
          continue;
        }

        activeDrivers.push({
          driverId,
          distanceKm: parseFloat(parseFloat(distStr).toFixed(2)),
          longitude: parseFloat(driverLon),
          latitude: parseFloat(driverLat),
          bearing: meta.bearing || 0,
          speed: meta.speed || 0,
          status: driverStatus,
          lastSeenAt: meta.updatedAt || Date.now()
        });

        if (activeDrivers.length >= limit) {
          break;
        }
      } else {
        staleDriverIds.push(driverId);
      }
    }

    if (staleDriverIds.length > 0) {
      this.client.zrem(config.redis.geoKey, ...staleDriverIds).catch((err) => {
        console.warn('[Redis Cleanup] Failed to evict stale drivers:', err.message);
      });
    }

    return activeDrivers;
  }

  /**
   * Retrieves single driver location and presence.
   */
  async getDriverLocation(driverId) {
    const presenceKey = `${config.redis.presenceKeyPrefix}${driverId}`;
    const metaKey = `${config.redis.metadataKeyPrefix}${driverId}`;

    const [presence, positions, rawMeta] = await Promise.all([
      this.client.get(presenceKey),
      this.client.geopos(config.redis.geoKey, driverId),
      this.client.get(metaKey)
    ]);

    if (!presence || !positions || !positions[0]) {
      return null;
    }

    const [lon, lat] = positions[0];
    let meta = {};
    if (rawMeta) {
      try {
        meta = JSON.parse(rawMeta);
      } catch (_) {}
    }

    return {
      driverId,
      longitude: parseFloat(lon),
      latitude: parseFloat(lat),
      bearing: meta.bearing || 0,
      speed: meta.speed || 0,
      status: meta.status || 'AVAILABLE',
      activeTripId: meta.activeTripId || null,
      isOnline: true,
      lastSeenAt: meta.updatedAt || Date.now()
    };
  }

  async removeDriver(driverId) {
    const pipeline = this.client.pipeline();
    pipeline.zrem(config.redis.geoKey, driverId);
    pipeline.del(`${config.redis.presenceKeyPrefix}${driverId}`);
    pipeline.del(`${config.redis.metadataKeyPrefix}${driverId}`);
    pipeline.del(this.activeTripKey(driverId));
    await pipeline.exec();
  }

  async healthCheck() {
    const reply = await this.client.ping();
    return reply === 'PONG';
  }

  async disconnect() {
    await this.client.quit();
  }
}

module.exports = new LocationRepository();
