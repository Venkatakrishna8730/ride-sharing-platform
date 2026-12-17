const path = require('path');
const grpc = require('@grpc/grpc-js');
const protoLoader = require('@grpc/proto-loader');
const config = require('./config');

const PROTO_PATH = path.join(__dirname, '..', 'proto', 'matching.proto');

const packageDefinition = protoLoader.loadSync(PROTO_PATH, {
  keepCase: true,
  longs: String,
  enums: String,
  defaults: true,
  oneofs: true
});

const matchingProto = grpc.loadPackageDefinition(packageDefinition).rideplatform.matching;

class MatchingGrpcClient {
  constructor() {
    this.client = new matchingProto.MatchingService(
      config.matchingGrpcUrl,
      grpc.credentials.createInsecure()
    );
  }

  offerAccepted(tripId, driverId) {
    return new Promise((resolve, reject) => {
      this.client.OfferAccepted({ trip_id: tripId, driver_id: driverId }, (err, response) => {
        if (err) return reject(err);
        resolve(response);
      });
    });
  }

  offerDeclined(tripId, driverId) {
    return new Promise((resolve, reject) => {
      this.client.OfferDeclined({ trip_id: tripId, driver_id: driverId }, (err, response) => {
        if (err) return reject(err);
        resolve(response);
      });
    });
  }

  close() {
    this.client.close();
  }
}

module.exports = new MatchingGrpcClient();
