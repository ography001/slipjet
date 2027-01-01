// Slipjet online: lists rooms, introduces players, hands out relay credentials. Match traffic does not pass through here.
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
      return env.LOBBY.get(env.LOBBY.idFromName("lobby")).fetch(req);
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
      ws.serializeAttachment({ ...me, code, info: String(m.info).slice(0, 300) });
      if (m.t === "host") send(ws, { t: "hosted", code });
    } else if (m.t === "list") {
      send(ws, { t: "rooms", rooms: all.filter(([, a]) => a.code).slice(0, 50).map(([, a]) => [a.code, a.info]) });
    } else if (m.t === "signal") {
      // a host answers a player by id; a player reaches a host by room code
      const to = all.find(([, a]) => me.code ? a.id === m.to : a.code === m.to);
      if (to) send(to[0], { t: "signal", from: me.id, data: m.data });
      else send(ws, { t: "gone" });
    }
  }
  webSocketClose(ws) { try { ws.close(); } catch {} ws.serializeAttachment({}); }
}
