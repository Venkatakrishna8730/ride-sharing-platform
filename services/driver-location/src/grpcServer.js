const path = require('path');
const grpc = require('@grpc/grpc-js');
const protoLoader = require('@grpc/proto-loader');
const config = require('./config');
const locationRepo = require('./redis');
const wsServer = require('./wsServer');

const PROTO_PATH = path.join(__dirname, '..', 'proto', 'driver_location.proto');

const packageDefinition = protoLoader.loadSync(PROTO_PATH, {
  keepCase: true,
  longs: String,
  enums: String,
  defaults: true,
  oneofs: true
});

const locationProto = grpc.loadPackageDefinition(packageDefinition).rideplatform.location;

class DriverLocationGrpcServer {
  constructor() {
    this.server = new grpc.Server();
  }

  start() {
    this.server.addService(locationProto.DriverLocationService.service, {
      FindNearby: async (call, callback) => {
        try {
          const {
            latitude,
            longitude,
            radius_km = 5,
            limit = 20,
            only_available = true
          } = call.request;

          const drivers = await locationRepo.getNearbyDrivers(
            longitude,
            latitude,
            radius_km || 5,
            limit || 20,
            Boolean(only_available)
          );

          callback(null, {
            drivers: drivers.map((d) => ({
              driver_id: d.driverId,
              latitude: d.latitude,
              longitude: d.longitude,
              distance_km: d.distanceKm,
              bearing: d.bearing,
              speed: d.speed,
              status: d.status,
              last_seen_at: d.lastSeenAt
            }))
          });
        } catch (err) {
          console.error('[gRPC FindNearby Error]', err.message);
          callback({
            code: grpc.status.INTERNAL,
            message: err.message
          });
        }
      },

      SendOffer: async (call, callback) => {
        try {
          const req = call.request;
          const result = wsServer.sendOfferToDriver(req.driver_id, {
            tripId: req.trip_id,
            riderId: req.rider_id,
            pickupLatitude: req.pickup_latitude,
            pickupLongitude: req.pickup_longitude,
            pickupAddress: req.pickup_address,
            dropoffLatitude: req.dropoff_latitude,
            dropoffLongitude: req.dropoff_longitude,
            dropoffAddress: req.dropoff_address,
            fareEstimate: req.fare_estimate,
            currency: req.currency || 'USD',
            surgeMultiplier: req.surge_multiplier || 1.0,
            expiresAt: Number(req.expires_at_epoch_ms)
          });

          callback(null, {
            delivered: result.delivered,
            reason: result.reason || ''
          });
        } catch (err) {
          console.error('[gRPC SendOffer Error]', err.message);
          callback({
            code: grpc.status.INTERNAL,
            message: err.message
          });
        }
      },

      UpdateDriverStatus: async (call, callback) => {
        try {
          const { driver_id, status, active_trip_id } = call.request;
          await locationRepo.setDriverStatus(driver_id, status, active_trip_id);
          callback(null, { updated: true });
        } catch (err) {
          console.error('[gRPC UpdateDriverStatus Error]', err.message);
          callback({
            code: grpc.status.INTERNAL,
            message: err.message
          });
        }
      }
    });

    return new Promise((resolve, reject) => {
      this.server.bindAsync(
        `0.0.0.0:${config.grpcPort}`,
        grpc.ServerCredentials.createInsecure(),
        (err, port) => {
          if (err) {
            return reject(err);
          }
          console.log(`[gRPC Server] DriverLocationService listening on port ${port}`);
          resolve(port);
        }
      );
    });
  }

  stop() {
    return new Promise((resolve) => {
      this.server.tryShutdown(() => resolve());
    });
  }
}

module.exports = new DriverLocationGrpcServer();
