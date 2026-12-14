const { WebSocketServer, WebSocket } = require('ws');
const url = require('url');
const config = require('./config');
const { verifyJwt } = require('./jwt');
const redisStore = require('./redisStore');

class NotificationWSServer {
  constructor() {
    this.wss = null;
    this.heartbeatTimer = null;
    this.userSockets = new Map(); // userId -> Set<WebSocket>
  }

  attach(httpServer) {
    this.wss = new WebSocketServer({ noServer: true });

    this.wss.on('connection', (ws, req, claims) => {
      this.handleConnection(ws, req, claims);
    });

    this.heartbeatTimer = setInterval(() => {
      this.sweepHeartbeats();
    }, config.heartbeatIntervalMs);

    console.log('[WS Server] Notification WebSocket Server initialized');
  }

  handleUpgrade(req, socket, head) {
    const parsedUrl = url.parse(req.url, true);
    if (parsedUrl.pathname !== '/ws/notifications') {
      socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
      socket.destroy();
      return;
    }

    const token = parsedUrl.query.token;
    if (!token) {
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
      console.warn('[WS Upgrade] Auth failed:', err.message);
      socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
      socket.destroy();
    }
  }

  async handleConnection(ws, req, claims) {
    const userId = claims.sub;
    ws.isAlive = true;
    ws.userId = userId;

    if (!this.userSockets.has(userId)) {
      this.userSockets.set(userId, new Set());
    }
    this.userSockets.get(userId).add(ws);

    // Step A4: SET conn:{riderId} (TTL)
    await redisStore.registerConnection(userId).catch((err) => {
      console.warn(`[Redis] Failed to register conn:${userId}:`, err.message);
    });

    ws.on('pong', () => {
      ws.isAlive = true;
      redisStore.refreshConnection(userId).catch(() => {});
    });

    ws.on('close', () => {
      const sockets = this.userSockets.get(userId);
      if (sockets) {
        sockets.delete(ws);
        if (sockets.size === 0) {
          this.userSockets.delete(userId);
          redisStore.removeConnection(userId).catch(() => {});
        }
      }
    });

    ws.on('error', (err) => {
      console.warn(`[WS Error] User ${userId}:`, err.message);
    });

    ws.send(
      JSON.stringify({
        type: 'CONNECTED',
        userId,
        role: claims.role || 'RIDER',
        message: 'Notification stream active'
      })
    );
  }

  /**
   * Step 17-18 / 22: Verifies conn:{userId} in Redis and pushes payload to active WS socket(s).
   */
  async pushToUser(userId, payload) {
    if (!userId) return false;

    const connected = await redisStore.isUserConnected(userId).catch(() => false);
    if (!connected) {
      return false;
    }

    const sockets = this.userSockets.get(userId);
    if (!sockets || sockets.size === 0) {
      return false;
    }

    const serialized = JSON.stringify(payload);
    let sent = false;
    for (const ws of sockets) {
      if (ws.readyState === WebSocket.OPEN) {
        ws.send(serialized);
        sent = true;
      }
    }
    return sent;
  }

  sweepHeartbeats() {
    if (!this.wss) return;
    this.wss.clients.forEach((ws) => {
      if (!ws.isAlive) {
        return ws.terminate();
      }
      ws.isAlive = false;
      ws.ping();
    });
  }

  getActiveConnectionsCount() {
    return this.wss ? this.wss.clients.size : 0;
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

module.exports = new NotificationWSServer();
