// Slipjet online: lists rooms, introduces players, hands out relay credentials. Also relays match data when a direct link fails.
import { DurableObject } from "cloudflare:workers";
const CORS = { "access-control-allow-origin": "*" };

export default {
  async fetch(req, env) {
    const path = new URL(req.url).pathname;
    if (path === "/ice") {
      let iceServers = [{ urls: ["stun:stun.cloudflare.com:3478"] }];
      if (env.TURN_KEY_ID && env.TURN_API_TOKEN) {
        const r = await fetch(`https://rtc.live.cloudflare.com/v1/turn/keys/${env.TURN_KEY_ID}/credentials/generate-ice-servers`, {
          method: "POST", body: '{"ttl":14400}',
          headers: { authorization: `Bearer ${env.TURN_API_TOKEN}`, "content-type": "application/json" },
        });
        if (r.ok) iceServers = [].concat((await r.json()).iceServers);
      }
      return Response.json({ iceServers }, { headers: CORS });
    }
    if (path === "/ws" && req.headers.get("upgrade") === "websocket")
      return env.LOBBY.get(env.LOBBY.idFromName("lobby-weur"), { locationHint: "weur" }).fetch(req);
    return new Response("Slipjet server is running.", { headers: CORS });
  },
};

export class Lobby extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }
  fetch() {
    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server);
    server.serializeAttachment({ id: crypto.randomUUID() });
    return new Response(null, { status: 101, webSocket: client });
  }
  webSocketMessage(ws, raw) {
    if (typeof raw !== "string" || raw.length > 20000) return;
    let m; try { m = JSON.parse(raw); } catch { return; }
    const me = ws.deserializeAttachment();
    const all = this.ctx.getWebSockets().map(s => [s, s.deserializeAttachment()]);
    const send = (s, o) => { try { s.send(JSON.stringify(o)); } catch {} };
    if (m.t === "host" || (m.t === "info" && me.code)) {
      let code = me.code;
      while (!code) {
        const c = Array.from({ length: 4 }, () => "ABCDEFGHJKLMNPQRSTUVWXYZ"[Math.random() * 24 | 0]).join("");
        if (!all.some(([, a]) => a.code === c)) code = c;
      }
      ws.serializeAttachment({ ...me, code, info: String(m.info).slice(0, 300), at: Date.now() });
      if (m.t === "host") send(ws, { t: "hosted", code });
    } else if (m.t === "list") {
      // hosts ping every 25 s; one silent for over 65 s is gone even if its socket never closed
      const rooms = [];
      for (const [s, a] of all) {
        if (!a.code) continue;
        const seen = Math.max(a.at || 0, this.ctx.getWebSocketAutoResponseTimestamp(s)?.getTime() || 0);
        if (Date.now() - seen > 65000) { s.serializeAttachment({ id: a.id }); try { s.close(1000, "stale"); } catch {} }
        else rooms.push([a.code, a.info]);
      }
      send(ws, { t: "rooms", rooms: rooms.slice(0, 50) });
    } else if (m.t === "signal") {
      // a host answers a player by id; a player reaches a host by room code
      const to = all.find(([, a]) => me.code ? a.id === m.to : a.code === m.to);
      if (to) send(to[0], { t: "signal", from: me.id, data: m.data });
      else send(ws, { t: "gone" });
    }
  }
  webSocketError(ws) { this.webSocketClose(ws); }
  webSocketClose(ws) { try { ws.close(); } catch {} ws.serializeAttachment({}); }
}
