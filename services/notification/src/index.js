const http = require('http');
const config = require('./config');
const redisStore = require('./redisStore');
const wsServer = require('./wsServer');
const pubSubSubscriber = require('./redisPubSub');
const kafkaConsumer = require('./kafkaConsumer');

const server = http.createServer(async (req, res) => {
  if (req.url === '/health' && req.method === 'GET') {
    try {
      const redisHealthy = await redisStore.healthCheck();
      res.writeHead(redisHealthy ? 200 : 503, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          status: redisHealthy ? 'UP' : 'DEGRADED',
          service: 'notification-service',
          redis: redisHealthy ? 'CONNECTED' : 'DISCONNECTED',
          kafkaConsumerRunning: kafkaConsumer.running,
          activeWebSockets: wsServer.getActiveConnectionsCount(),
          timestamp: new Date().toISOString()
        })
      );
    } catch (err) {
      res.writeHead(503, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ status: 'DOWN', error: err.message }));
    }
    return;
  }

  res.writeHead(404, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify({ status: 404, error: 'Not Found' }));
});

wsServer.attach(server);

server.on('upgrade', (req, socket, head) => {
  wsServer.handleUpgrade(req, socket, head);
});

server.listen(config.port, async () => {
  console.log(`[Notification Service] HTTP/WS Listening on port ${config.port}`);
  await pubSubSubscriber.start();
  kafkaConsumer.start();
});

const shutdown = async () => {
  console.log('[Notification Service] Shutting down...');
  wsServer.close();
  await kafkaConsumer.stop();
  await pubSubSubscriber.stop();
  server.close(async () => {
    await redisStore.disconnect();
    process.exit(0);
  });
};

process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
