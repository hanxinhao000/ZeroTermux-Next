// Cloudflare Worker backing the app's "Workers" sync transport.
//
// One deployment holds one dataset: the two objects the app syncs, `config` (the plaintext
// configuration JSON) and `keys` (the passphrase-sealed private keys). Both live in a single
// KV namespace under `sync/<name>` with {version, modifiedAt} metadata, so PUTs are atomic
// per object and GET/HEAD report the version without transferring the body.
//
// Deploy from the Cloudflare dashboard — no CLI, npm or build step needed:
//
//   1. Open the Cloudflare dashboard, go to "Workers & Pages", press "Create", pick the
//      "Hello World" template and deploy it.
//   2. Open the new Worker, open its code editor, delete the default code, paste this entire
//      file, and press Deploy.
//   3. In "Storage & Databases" → "KV", create a namespace (any name, e.g. SYNC_KV).
//   4. Back on the Worker, open "Settings" → "Bindings", add a KV namespace binding; the
//      variable name must be exactly SYNC_KV and the namespace is the one just created.
//   5. In the Worker's "Settings" → "Variables and Secrets", add a Secret named SYNC_TOKEN
//      with a long random value you also keep for the app, e.g.:
//         openssl rand -hex 32
//   6. Copy the Worker's address (https://<name>.<subdomain>.workers.dev), then in the app
//      choose Sync → Workers, paste the address and the same token.
//
// Other ways to deploy: the Deploy to Cloudflare button, or wrangler with the wrangler.toml
// next to this file (doc/runtime.md, "App sync").
//
// Errors the app maps to its own messages: a missing KV binding answers
// {"error":"missing_kv_binding"}, a missing token {"error":"missing_token"}, and a wrong
// token 401 {"error":"unauthorized"}. Every error also carries an X-Sync-Error header so
// HEAD requests — which cannot return a body — report the same kind.

const KV_PREFIX = "sync/";

export default {
  async fetch(request, env) {
    const name = new URL(request.url).pathname.match(/^\/v1\/(config|keys)$/)?.[1];
    if (!name) return error("not_found", 404);
    if (!env.SYNC_KV) return error("missing_kv_binding", 500);
    if (!env.SYNC_TOKEN) return error("missing_token", 500);
    if (!tokenMatches(request.headers.get("Authorization"), `Bearer ${env.SYNC_TOKEN}`)) {
      return error("unauthorized", 401);
    }

    const key = KV_PREFIX + name;
    if (request.method === "GET" || request.method === "HEAD") {
      const stored = await env.SYNC_KV.getWithMetadata(key, "text");
      if (stored.value === null) return error("not_found", 404);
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
      // Conditional writes: If-None-Match: * creates only, If-Match: <version> replaces only
      // the version the client read. A failed precondition answers 412 so the app retries the
      // whole read-compare-write cycle instead of overwriting blindly.
      const ifNoneMatch = request.headers.get("If-None-Match");
      const ifMatch = request.headers.get("If-Match");
      const exists = previous.value !== null;
      if (ifNoneMatch === "*" && exists) return error("precondition_failed", 412);
      if (ifMatch === "*" && !exists) return error("precondition_failed", 412);
      if (ifMatch !== null && ifMatch !== "*") {
        const expected = Number(ifMatch);
        const current = previous.metadata?.version ?? 0;
        if (!exists || !Number.isFinite(expected) || expected !== current) {
          return error("precondition_failed", 412);
        }
      }
      const version = (previous.metadata?.version ?? 0) + 1;
      const modifiedAt = Date.now();
      await env.SYNC_KV.put(key, body, { metadata: { version, modifiedAt } });
      return json({ version, modifiedAt }, 200);
    }

    return error("method_not_allowed", 405);
  },
};

function json(body, status, headers = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...headers },
  });
}

function error(kind, status) {
  return json({ error: kind }, status, { "X-Sync-Error": kind });
}

// Compares in constant time so response timing does not reveal how much of the token matched.
function tokenMatches(presented, expected) {
  const encoder = new TextEncoder();
  const a = encoder.encode(presented ?? "");
  const b = encoder.encode(expected);
  if (a.byteLength !== b.byteLength) return false;
  return crypto.subtle.timingSafeEqual(a, b);
}
