const { WebSocketServer, WebSocket } = require('ws');
const url = require('url');
const config = require('./config');
const { verifyJwt } = require('./jwt');
const locationRepo = require('./redis');
const kafkaProducer = require('./kafka');
const matchingClient = require('./grpcClient');

class DriverLocationWSServer {
  constructor() {
    this.wss = null;
    this.heartbeatTimer = null;
    this.activeSockets = new Map(); // driverId -> ws
  }

  attach(httpServer) {
    this.wss = new WebSocketServer({
      noServer: true
    });

    this.wss.on('connection', (ws, req, claims) => {
      this.handleConnection(ws, req, claims);
    });

    // Start heartbeat sweeper
    this.heartbeatTimer = setInterval(() => {
      this.sweepHeartbeats();
    }, config.heartbeatIntervalMs);

    console.log('[WebSocket Server] Driver Location WS Server initialized');
  }

  /**
   * Performs authentication during HTTP Upgrade handshake before socket creation.
   */
  handleUpgrade(req, socket, head) {
    const parsedUrl = url.parse(req.url, true);
    const pathname = parsedUrl.pathname;

    if (pathname !== '/ws/driver/location') {
      socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
      socket.destroy();
      return;
    }

    const token = parsedUrl.query.token;
    if (!token) {
      console.warn('[WS Upgrade] Rejected: missing token query param');
      socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
      socket.destroy();
      return;
    }

    try {
      const claims = verifyJwt(token, config.jwtSecret);
      this.wss.handleUpgrade(req, socket, head, (ws) => {
        this.wss.emit('connection', ws, req, claims);
      });
    } catch (err) {
      console.warn('[WS Upgrade] Authentication failed:', err.message);
      socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
      socket.destroy();
    }
  }

  /**
   * Pushes a ride OFFER down the driver's persistent WebSocket (Step 10).
   */
  sendOfferToDriver(driverId, offerPayload) {
    const ws = this.activeSockets.get(driverId);
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      return { delivered: false, reason: `Driver ${driverId} is not connected over WebSocket` };
    }

    ws.send(
      JSON.stringify({
        type: 'OFFER',
        ...offerPayload
      })
    );
    return { delivered: true };
  }

  handleConnection(ws, req, claims) {
    const driverId = claims.sub;
    ws.isAlive = true;
    ws.driverId = driverId;

    // Disconnect any existing socket for the same driverId (prevent ghost duplicate sessions)
    if (this.activeSockets.has(driverId)) {
      const oldWs = this.activeSockets.get(driverId);
      try {
        oldWs.terminate();
      } catch (_) {}
    }
    this.activeSockets.set(driverId, ws);

    ws.on('pong', () => {
      ws.isAlive = true;
    });

    ws.on('message', async (data) => {
      try {
        const payload = JSON.parse(data.toString());
        const msgType = payload.type ? String(payload.type).toUpperCase() : 'LOCATION_UPDATE';

        // Handle Driver Offer ACCEPT / DECLINE over WebSocket (Steps 11-12)
        if (msgType === 'ACCEPT' || msgType === 'DECLINE') {
          const tripId = payload.tripId;
          if (!tripId) {
            ws.send(JSON.stringify({ type: 'ERROR', error: 'tripId is required for offer response' }));
            return;
          }

          try {
            const grpcResp =
              msgType === 'ACCEPT'
                ? await matchingClient.offerAccepted(tripId, driverId)
                : await matchingClient.offerDeclined(tripId, driverId);

            if (ws.readyState === WebSocket.OPEN) {
              ws.send(
                JSON.stringify({
                  type: 'OFFER_ACK',
                  action: msgType,
                  tripId,
                  success: grpcResp.success,
                  message: grpcResp.message
                })
              );
            }
          } catch (grpcErr) {
            console.error(`[WS Offer ${msgType} Error] Driver ${driverId}, Trip ${tripId}:`, grpcErr.message);
            if (ws.readyState === WebSocket.OPEN) {
              ws.send(
                JSON.stringify({
                  type: 'OFFER_ACK',
                  action: msgType,
                  tripId,
                  success: false,
                  message: grpcErr.message
                })
              );
            }
          }
          return;
        }

        // Standard GPS Location Ingestion (Steps A2 & 19-23)
        const { latitude, longitude, bearing, speed, status, tripId, activeTripId } = payload;

        if (
          typeof latitude !== 'number' ||
          typeof longitude !== 'number' ||
          latitude < -90 ||
          latitude > 90 ||
          longitude < -180 ||
          longitude > 180
        ) {
          ws.send(JSON.stringify({ error: 'Invalid coordinates' }));
          return;
        }

        const result = await locationRepo.updateDriverLocation(
          driverId,
          longitude,
          latitude,
          bearing,
          speed,
          status || null,
          tripId || activeTripId || null
        );

        const timestamp = Date.now();

        // Step 20: Publish live position to trip:{id}:location via Redis Pub/Sub
        if (result.activeTripId) {
          locationRepo
            .publishTripLocation(result.activeTripId, {
              type: 'DRIVER_LOCATION',
              tripId: result.activeTripId,
              driverId,
              latitude,
              longitude,
              bearing: parseFloat(bearing) || 0,
              speed: parseFloat(speed) || 0,
              timestamp
            })
            .catch((err) => {
              console.warn(`[Redis PubSub Error] Trip ${result.activeTripId}:`, err.message);
            });
        }

        // Step 23: Publish location history to Kafka topic driver.location (non-blocking)
        kafkaProducer
          .publishLocation({
            driverId,
            tripId: result.activeTripId,
            latitude,
            longitude,
            bearing: parseFloat(bearing) || 0,
            speed: parseFloat(speed) || 0,
            status: result.status,
            timestamp
          })
          .catch(() => {});

        if (ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ ack: true, timestamp }));
        }
      } catch (err) {
        console.error(`[WS Ingest Error] Driver ${driverId}:`, err.message);
        if (ws.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ error: 'Malformed location packet' }));
        }
      }
    });

    ws.on('close', () => {
      if (this.activeSockets.get(driverId) === ws) {
        this.activeSockets.delete(driverId);
      }
    });

    ws.on('error', (err) => {
      console.warn(`[WS Error] Driver ${driverId}:`, err.message);
    });

    // Send connection greeting
    ws.send(
      JSON.stringify({
        connected: true,
        driverId,
        message: 'Driver location stream active'
      })
    );
  }

  sweepHeartbeats() {
    if (!this.wss) return;

    this.wss.clients.forEach((ws) => {
      if (!ws.isAlive) {
        console.log(`[WS Heartbeat] Terminating inactive socket for driver ${ws.driverId}`);
        return ws.terminate();
      }
      ws.isAlive = false;
      ws.ping();
    });
  }

  getActiveConnectionsCount() {
    return this.activeSockets.size;
  }

  close() {
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
    }
    if (this.wss) {
      this.wss.close();
    }
  }
}

module.exports = new DriverLocationWSServer();
