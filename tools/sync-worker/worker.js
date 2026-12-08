// Cloudflare Worker backing the app's "Workers" sync transport.
//
// One deployment holds one dataset: the two objects the app syncs, `config` (the plaintext
// configuration JSON) and `keys` (the passphrase-sealed private keys). Both live in a single
// KV namespace under `sync/<name>` with {version, modifiedAt} metadata, so PUTs are atomic
// per object and GET/HEAD report the version without transferring the body.
//
// Deploy (see doc/runtime.md for the full steps):
//   wrangler kv namespace create SYNC_KV        # paste the id into wrangler.toml
//   wrangler secret put SYNC_TOKEN              # the bearer token the app sends
//   wrangler deploy

const KV_PREFIX = "sync/";

export default {
  async fetch(request, env) {
    const name = new URL(request.url).pathname.match(/^\/v1\/(config|keys)$/)?.[1];
    if (!name) return json({ error: "not_found" }, 404);
    if (!env.SYNC_TOKEN || !env.SYNC_KV) return json({ error: "server_misconfigured" }, 500);
    if (request.headers.get("Authorization") !== `Bearer ${env.SYNC_TOKEN}`) {
      return json({ error: "unauthorized" }, 401);
    }

    const key = KV_PREFIX + name;
    if (request.method === "GET" || request.method === "HEAD") {
      const stored = await env.SYNC_KV.getWithMetadata(key, "text");
      if (stored.value === null) return json({ error: "not_found" }, 404);
      const meta = stored.metadata || {};
      const headers = {
        "Content-Type": "application/octet-stream",
        "X-Sync-Version": String(meta.version ?? 0),
        "X-Sync-Modified-At": String(meta.modifiedAt ?? 0),
        "X-Sync-Size": String(new TextEncoder().encode(stored.value).length),
      };
      if (request.method === "HEAD") return new Response(null, { status: 200, headers });
      return new Response(stored.value, { status: 200, headers });
    }

    if (request.method === "PUT") {
      const body = await request.text();
      const previous = await env.SYNC_KV.getWithMetadata(key, "text");
      const version = (previous.metadata?.version ?? 0) + 1;
      const modifiedAt = Date.now();
      await env.SYNC_KV.put(key, body, { metadata: { version, modifiedAt } });
      return json({ version, modifiedAt }, 200);
    }

    return json({ error: "method_not_allowed" }, 405);
  },
};

function json(body, status) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}
