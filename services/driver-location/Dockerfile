FROM node:20-alpine
WORKDIR /app
COPY package*.json ./
RUN npm install --omit=dev
COPY proto/ ./proto/
COPY src/ ./src/
COPY public/ ./public/
EXPOSE 8081 9081
USER node
CMD ["node", "src/index.js"]
