# RemoteDroid Domain Relay (Port 443 HTTPS)

Because Tesla's built-in browser blocks RFC1918 local IPs (`10.x` / `192.168.x`) and Samsung Android 15 tethering blocks incoming hotspot connections to local `VpnService` TUN IPs (`9.9.0.1`), this lightweight relay lets both your phone and Tesla connect over standard **HTTPS port `443`** on your purchased domain.

---

## Option A: Deploy on a VPS with Automatic Let's Encrypt HTTPS (Recommended)

1. Point a DNS `A` record for your subdomain (e.g. `stream.yourdomain.com`) to your VPS IP.
2. Update `relay/Caddyfile` with your domain and set a strong `RELAY_SECRET` in `relay/docker-compose.yml`.
3. From the `relay/` directory on your VPS:
   ```bash
   docker compose up -d --build
   ```
4. Caddy automatically provisions a trusted Let's Encrypt TLS certificate on port `443` and proxies HTTPS + WSS to the Node relay.

---

## Option B: Quick Local Testing via Cloudflare Tunnel (No VPS Needed)

If your domain uses Cloudflare DNS, you can run the relay right on your Mac:

1. Start the relay locally:
   ```bash
   cd relay
   npm install
   RELAY_SECRET="change-me" node server.js
   ```
2. Expose it on your domain over HTTPS port `443` with `cloudflared`:
   ```bash
   cloudflared tunnel --url http://localhost:8080
   ```
   *(Or bind it permanently to `https://stream.yourdomain.com` via a named Cloudflare Tunnel.)*

---

## Configure RemoteDroid App

1. Open **Settings -> Domain Relay Uplink (Port 443)** in RemoteDroid.
2. Enter:
   - **Relay Base URL:** `https://stream.yourdomain.com`
   - **Room ID:** e.g. `tesla1`
   - **Relay Ingest Secret:** matching `RELAY_SECRET`
3. On the **Dashboard**, select **Domain Relay (443)** and tap **Start Streaming**.
4. Open `https://stream.yourdomain.com/?room=tesla1` in your Tesla browser.
