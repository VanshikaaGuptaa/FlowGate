# 🌉 FlowGate — Smart API Rate Limiter & Gateway

FlowGate is a smart "gatekeeper" for your web services. It makes sure too many requests don't crash your server by putting them in a queue and letting them through at a safe, controlled pace.
Live : https://flowgate.website/
---

## 🤔 What Problem Does It Solve?

Imagine 100 people try to hit your API at once. Without a gatekeeper, your server crashes. FlowGate:
1. **Accepts every request immediately** — returns `202 Accepted` right away
2. **Puts them in a queue** (RabbitMQ) — like a waiting line
3. **Forwards them to your backend slowly and safely** — at exactly the rate you configure

---

## ✨ Key Features

| Feature | What it does |
|---|---|
| 🪣 **Token Bucket Rate Limiting** | Per API key. Tokens refill over time; each request uses one. |
| 🌍 **Global Rate Limiter** | Server-wide cap of 50 req/sec. Returns `503` if the whole system is too busy. |
| 📬 **Async Queue (RabbitMQ)** | Requests are queued and consumed safely in the background. |
| 🔑 **Per-API-Key Control** | Each key has its own `capacity` (burst size) and `refillRate` (tokens/sec). |
| 👤 **User Accounts & JWT Auth** | Users register/login and manage only their own API keys. |
| 📊 **Live Status Dashboard** | See APIs as `ACTIVE`, `RATE_LIMITED`, or `INACTIVE` in real time. |
| 🧹 **Auto Redis Cleanup** | Stale rate-limit state is cleared automatically on startup. |

---

## 🏗️ How It Works

```
[Client]
   │  POST /proxy  +  X-API-Key header  +  JSON body { path, method, data }
   ▼
[FlowGate Gateway :8080]
   ├─ Validate API key (Redis)                     → 401 if unknown
   ├─ Global rate limit check (FLOWGATE_GLOBAL_RPS) → 503 if over
   ├─ Publish to the key's own RabbitMQ queue
   │    and wait for the broker's confirmation      → 202 (or 503 "could not queue request, retry")
   ▼
[RabbitMQ]   exchange flowgate.exchange
   ├─ queue flowgate.q.<limitId>   (one per rate limit, durable, ordered)
   ├─ queue flowgate.q.<limitId>
   └─ queue flowgate.dlq           (requests that could not be delivered)
   ▼
[One worker per queue]   (waiting in one queue never slows another)
   ├─ Takes a token from the bucket rate_limit:<limitId>
   ├─ Forwards the request to the key's targetUrl
   └─ Success / permanent error → done.  Temporary error → wait and retry the same request.
   ▼
[Your Backend :9000]
```

**Routes and keys.** A **route** is one upstream: a target URL plus ONE rate limit. You create API keys
*under* a route, and **all keys of a route share that limit automatically**: one queue, one token bucket,
one retry/pause state. Think of a payment provider that allows you 50 requests a second in total: make it
one route, then give the checkout service and the refund service their own keys under it. Keys are
identities (who is calling, revocation, per-key numbers); the route is what you are protecting.

- The gateway looks up key → route (`api_key:<key>` has `routeId`; `route:<routeId>` has `targetUrl`,
  `capacity`, `refillRate`, `maxQueuedPerKey`, `maxRetryAgeSeconds`). The route id is the *limit id*:
  the queue is `flowgate.q.<routeId>`, the bucket `rate_limit:<routeId>`, the pause state
  `circuit:<routeId>`.
- Requests from all keys of a route wait in **one FIFO queue** and go out in arrival order.
- **Per-key cap.** A key may have only `maxQueuedPerKey` requests waiting (default 1000, editable per
  route, with an optional override per key). Over the cap that key gets `429 queue_full` with
  `Retry-After`; other keys of the route are not affected, so one noisy key cannot fill the shared queue.
  A request counts until it is finally acked (delivered, rejected or dead-lettered). Fair sharing between
  keys inside one route (instead of strict arrival order) is a possible later addition.
- Editing a route (rate, target URL, cap) applies at once, also to requests already queued.
- Keys created before routes existed are migrated automatically: each becomes a route of its own with
  the same id, so nothing changes for them.

**Queues.** Queues are created the first time something is published to them. Each is a durable quorum
queue with *single active consumer*: if you run several gateway instances (`docker compose up --scale
proxy=3`), only one of them reads a given queue at a time, which keeps requests in order and gives
automatic failover. Every 10 seconds each gateway scans Redis (`SCAN api_key:*`) so that keys created
through the management service, or seen first by another instance, get a consumer. When a key has been
deleted **and** its queue is empty, the consumer and the queue are removed. A queue that still holds
messages is never deleted; those messages are dead-lettered with reason `API_KEY_DELETED`.

**Old queue.** `throttle.queue.v2` (the pre-upgrade shared queue) is still drained: every message in it is
moved to its per-limit queue. This can be removed in a later release.

---

## 🧩 Project Structure

```
FlowGate/
├── application/          🧠 Gateway (rate limiter + proxy + queue worker)
├── UserRateLimiter/      🎛️  Management API (users, routes, API keys)
├── user-rate-limiter-ui/ 🖥️  React Dashboard
├── demo/                 🏪 Sample backend being protected
└── load_test.py          🧪 Load testing script
```

---

## 🔧 Two Types of Rate Limiting

### 🌍 Global Rate Limiter
- Checks **total** requests per second across all API keys
- Default limit: **50 req/sec**
- If exceeded → `503 Service Unavailable` (before even checking the API key)

### 🪣 Per-Key Token Bucket
- Each route has its own bucket of tokens in Redis (`rate_limit:<routeId>`), described by `capacity`
  and `refillRate` in the route's `route:<routeId>` hash. All keys of the route draw from this one bucket
- Each attempt to call your backend consumes 1 token; tokens refill at `refillRate` per second
- If the bucket is empty, the worker asks Redis exactly when the next token will exist and sleeps until
  then (at least 10 ms, at most 1 s per sleep). It does not poll, and no request is dropped
- Retries take a token too, so a failing backend is never hit faster than the limit allows
- The bucket check is one atomic Lua script that returns `{allowed, tokensLeft, waitMs}`

---

## 🔁 Retries & failures

FlowGate's promise is that a request you got a `202` for is not lost just because your backend was
having a bad moment. Think of a shop sending payment calls through FlowGate: if the payment provider
returns an error or rate-limits you, the customer's payment is retried, not forgotten.

**What counts as a failure?**

| Backend answer | What FlowGate does |
|---|---|
| `2xx` | Done. |
| `4xx` (except 408, 425, 429), e.g. `400`, `402`, `404`; also `1xx`/`3xx` (redirects are not followed) | **Not retried** (a declined payment is an answer, not an error), but also not forgotten: the request goes to `flowgate.dlq` with reason `UPSTREAM_REJECTED`, `x-last-status` and the first 2 KB of the response in `x-last-body`. The backend counts as alive for pausing purposes. |
| `408`, `425`, `429`, any `5xx` | Retried. |
| Timeout, connection refused or reset, DNS failure | Retried. |

**How does it retry?** The request stays at the front of its queue and is retried there, so requests for
the same limit are never reordered, and other limits keep flowing. The wait before each retry is random
between 0 and `min(60 s, 1 s × 2^attempt)` ("exponential backoff with full jitter", so many failing
requests do not hammer the backend in step). If the backend sends a `Retry-After` header with a 429 or
503 (seconds or a date), FlowGate waits at least that long, plus up to 1 second.

**Pausing a struggling backend.** After 5 failures in a row, the whole limit is paused (state `OPEN` in
the Redis hash `circuit:<limitId>`): 5 s at first, doubling up to 5 min. When the pause ends, one request
is sent as a test. If it works, everything resumes; if not, the pause gets longer. A `429` pauses the
limit straight away for the `Retry-After` time.

**When does it give up?** When the next attempt would be more than one hour after the request was
accepted (`flowgate.retry.max-age-seconds`; override per key with a `maxRetryAgeSeconds` field in
`api_key:<key>`), or when the key was deleted. **The maximum retry age is capped at 2 hours** (just under
it, in fact: `flowgate.queue.consumer-timeout-ms` minus a minute), whatever you configure, because a request
being retried is held unacked and RabbitMQ would otherwise close the channel. The request is then moved to the dead-letter queue
`flowgate.dlq` with headers `x-api-key`, `x-limit-id`, `x-reason` (`MAX_AGE_EXCEEDED`, `UPSTREAM_REJECTED`,
`API_KEY_DELETED`, `INVALID_REQUEST`, ...), `x-attempts`, `x-last-status`, `x-last-error`, `x-last-body`,
`x-enqueued-at`, `x-failed-at`,
and the counter `metrics:failed:<limitId>` goes up. Nothing reads that queue yet; it is the list a future
dashboard can show and replay from.

**Restarts.** A request is only removed from RabbitMQ after it was delivered, rejected or dead-lettered.
If a gateway stops or crashes while a request is waiting or retrying, RabbitMQ hands it to a gateway again.
In the rare case of a crash between a successful delivery and the acknowledgement, the backend may
see the request twice (at-least-once delivery), so make your backend tolerate repeats for the same payment.

**Try it with docker compose.** The `demo` container has two misbehaving endpoints. Create an API key whose
target URL is `http://demo:9000`, then send:

```bash
# 503 for the first 3 calls, then 200 (use a new id for a fresh run)
curl -X POST http://localhost:3000/proxy -H "X-API-Key: <key>" -H "Content-Type: application/json"      -d '{"path":"/flaky?failures=3&id=run1","method":"POST","data":{"order":1}}'

# 429 with Retry-After: 5, once, then 200
curl -X POST http://localhost:3000/proxy -H "X-API-Key: <key>" -H "Content-Type: application/json"      -d '{"path":"/ratelimited?retryAfter=5&times=1&id=run1","method":"POST"}'
```

Watch the retries with `docker compose logs -f proxy demo` and the dead-letter queue in the RabbitMQ UI
(`http://localhost:15672`, queue `flowgate.dlq`).

All numbers above are configurable under `flowgate.*` in `application/src/main/resources/application.yml`.

---

## 📄 Reports: what happened to my requests

`202` only means "accepted". The gateway keeps a short history of every accepted request so you can see
whether it was delivered, how many attempts it took, and why it failed.

**Status of a request:** `QUEUED` (waiting its turn) → `RETRYING` (an attempt failed, another is
scheduled) → `DELIVERED` (your server accepted it) or `FAILED` (it will never be delivered; the reason is
one of `UPSTREAM_REJECTED`, `MAX_AGE_EXCEEDED`, `API_KEY_DELETED`, `INVALID_REQUEST`,
`INVALID_KEY_CONFIG`). Every attempt is recorded with its time, HTTP status and the wait before the next try.

**In the dashboard:** open a route and click **📄 Report**. You get totals, success rate, how long requests
took from accepted to delivered (median, 95th percentile, slowest), a timeline, the reasons requests
failed, a breakdown by API key, and a filterable list (status, key, path or request id). Click a request
for its full timeline and the start of your server's last response. **Export CSV** downloads the list.

**From your own code:** ask about one request with the key that sent it.
```http
GET /proxy/requests/<requestId>
X-API-Key: <the key that sent it>
```
```json
{"requestId":"…","status":"DELIVERED","attempts":3,"lastStatus":200,
 "events":[{"type":"ACCEPTED"},{"type":"ATTEMPT_FAILED","attempt":1,"status":503,"retryInMs":855},
           {"type":"ATTEMPT_FAILED","attempt":2,"status":503,"retryInMs":1922},
           {"type":"DELIVERED","attempt":3,"status":200}]}
```
A key sees only its own requests (anything else is `404`).

**What is stored, and for how long:** per request only the method, path, timestamps, status, attempt
history and a short piece (500 characters) of the last error or response body; never the request body or
headers. Records expire after `flowgate.report.retention-days` (default 7) and each route keeps at most
`flowgate.report.max-per-route` (default 5000) newest requests, so a very busy route's report covers a
shorter time than 7 days. The history lives in Redis (`req:<id>`, `req_events:<id>`, `req_index:<routeId>`);
losing Redis loses reports, not requests. A request the gateway rejects at the door (`401`, `429`,
`503`) is not recorded, because it was never accepted.

---

## 🛠️ What You Need

| Tool | Purpose |
|---|---|
| **Java 17** | Runs the backend services |
| **Redis** | Stores rate limit state and API key configs |
| **RabbitMQ** | The message queue holding pending requests |
| **Node.js** | Runs the React dashboard (optional) |

---

## 🚀 Getting Started

### 1. Start the Sample Backend
```bash
cd demo
./mvnw.cmd spring-boot:run
# Runs on port 9000
```

### 2. Start the Management API
```bash
cd UserRateLimiter
./mvnw.cmd spring-boot:run
# Runs on port 8081
```

### 3. Start FlowGate Gateway
```bash
cd application
./mvnw.cmd spring-boot:run
# Runs on port 8080
```

### 4. (Optional) Start the Dashboard
```bash
cd user-rate-limiter-ui
npm install && npm run dev
# Opens at http://localhost:5173
```

---

## 🔑 Create Your First API Key

**Register:**
```http
POST http://localhost:8081/auth/register
Content-Type: application/json
{ "email": "you@example.com", "password": "yourpassword" }
```

**Login** (save the returned `token`):
```http
POST http://localhost:8081/auth/login
Content-Type: application/json
{ "email": "you@example.com", "password": "yourpassword" }
```

**Create a route** (a target URL and one shared rate):
```http
POST http://localhost:8081/routes
Authorization: Bearer <token>
Content-Type: application/json
{ "name": "Payment gateway", "targetUrl": "http://localhost:9000",
  "capacity": 10, "refillRate": 2, "maxQueuedPerKey": 1000 }
```

**Add API keys under it** (use the route `id` from the response):
```http
POST http://localhost:8081/routes/<id>/keys
Authorization: Bearer <token>
Content-Type: application/json
{ "name": "checkout" }
```
> Save the `apiKey` from the response! Add as many keys as you like; they all share the route's rate.
> The dashboard does the same thing: create a route, then **Add key** on its card.

**Or set one manually in Redis (quick test):**
```bash
hset route:MY_ROUTE capacity 10 refillRate 5 targetUrl http://localhost:9000 maxQueuedPerKey 1000
hset api_key:MY_KEY routeId MY_ROUTE
```

---

## 📡 Sending Requests Through the Gateway

All requests go to **one single endpoint**: `POST /proxy`

The path and optional payload are sent in the **JSON body** — not in the URL.

### Request format
```http
POST http://localhost:8080/proxy
X-API-Key: <your-api-key>
Content-Type: application/json

{
  "path":   "/orders",
  "method": "POST",
  "data":   { "item": "book", "qty": 2 }
}
```

| Field | Required | Description |
|---|---|---|
| `path` | ✅ Yes | Endpoint to forward to (e.g. `/orders`) |
| `method` | ❌ Optional | HTTP verb — defaults to `POST` |
| `data` | ❌ Optional | Payload forwarded to your backend |

### Response
```
202 Accepted
{"status":"QUEUED","requestId":"5201e2e0-f7bb-4df3-8605-cd482982cfb2","message":"Request accepted and queued"}
```
Keep the `requestId`: it is how you find out later what happened to the request (see Reports below).

---

## 🧪 Load Testing

### PowerShell (send 20 requests at once)
```powershell
1..20 | ForEach-Object {
    $id = $_
    try {
        $body = @{ path = "/orders"; method = "POST"; data = @{ item = "book"; qty = 2 } } | ConvertTo-Json
        $resp = Invoke-RestMethod -Uri "http://localhost:8080/proxy" `
                                  -Method Post `
                                  -Headers @{"X-API-Key"="<your-api-key>"} `
                                  -Body $body `
                                  -ContentType "application/json"
        Write-Host "Request ${id}: Queued - $resp" -ForegroundColor Green
    } catch {
        $statusCode = $_.Exception.Response.StatusCode.value__
        Write-Host "Request ${id}: Failed ($statusCode)" -ForegroundColor Yellow
    }
}
```

### Python
```bash
python load_test.py
```

### What you'll see
- **All requests return `202`** instantly — they are queued, not rejected
- **In the gateway console:** requests forwarded one by one at your configured rate
- **If you send >50 req/sec:** some return `503` from the global limiter

---

## 📡 API Reference

### Gateway — `application` (port 8080)
| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/proxy` | Send a proxied request. Requires `X-API-Key` header + JSON body with `path`. |
| `GET` | `/proxy/requests/{requestId}` | What happened to a request you sent. Requires the `X-API-Key` that sent it. |
| `POST` | `/rate-limit/check?key=X&capacity=10&refillRate=1` | Take a token from bucket `rate_limit:X` if there is one. Returns `{"allowed": true, "tokensLeft": 9}`, or `{"allowed": false, "tokensLeft": 0, "retryAfterMs": 750}` (time until the next token). Uses the same bucket as real traffic. |

### Management API — `UserRateLimiter` (port 8081)
| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/auth/register` | Register a new user |
| `POST` | `/auth/login` | Login and get JWT token |
| `GET` | `/routes` | Your routes with their keys, queue depth per route and per key, and status `ACTIVE`/`PAUSED` (JWT required) |
| `POST` | `/routes` | Create a route: `name`, `targetUrl`, `capacity`, `refillRate`, optional `maxQueuedPerKey`, `maxRetryAgeSeconds` |
| `PUT` | `/routes/{id}` | Change a route; applies immediately, also to queued requests |
| `DELETE` | `/routes/{id}?deleteKeys=true` | Delete a route. Without `deleteKeys=true` it refuses (409) while the route still has keys |
| `POST` | `/routes/{id}/keys` | Create an API key under a route: `name`, optional `queueCap` |
| `DELETE` | `/routes/{id}/keys/{keyId}` | Delete a key. Its queued requests are dead-lettered (`API_KEY_DELETED`) |
| `GET` | `/routes/{id}/report?window=1h\|24h\|7d` | Totals, success rate, latency, failure reasons, per-key breakdown and timeline for a route |
| `GET` | `/routes/{id}/requests?status=&keyId=&q=&limit=&before=` | One page of the route's requests, newest first (`status` = `DELIVERED`, `FAILED`, `PENDING` or `QUEUED`/`RETRYING`; pass the previous page's `nextBefore` as `before`) |
| `GET` | `/routes/{id}/requests/{requestId}` | One request with every attempt |
| `POST` / `GET` | `/apis` | Older one-API-one-key calls, kept for compatibility (each API is a route with one key) |
| WebSocket | `/ws/metrics/{apiKey}` and `/ws/metrics/route/{routeId}` | Live per-second numbers for one key, or for the whole route |

---

## 📊 API Key Status

| Status | Meaning |
|---|---|
| ✅ `ACTIVE` | Key exists in Redis, not being throttled |
| 🔴 `RATE_LIMITED` | Token bucket empty — requests are waiting |
| ⚫ `INACTIVE` | Key not found in Redis |

---

## 🧹 Clearing State Between Tests

**Redis** (auto-cleared on startup):
```bash
redis-cli --scan --pattern "rate_limit:*" | xargs redis-cli del
redis-cli del global:rps
```

**RabbitMQ queue** — open **http://localhost:15672** → Queues → `throttle.queue.v2` → **Purge Messages**

---

## ⚠️ Common Fixes

| Problem | Fix |
|---|---|
| `Connection refused` | Make sure Redis and RabbitMQ are running |
| `400 Bad Request` from `/proxy` | Missing `path` field in your JSON body |
| `401` on `/proxy` | `X-API-Key` header is missing or not registered in Redis |
| `401` on `/apis` | Missing `Authorization: Bearer <token>` header |
| `503 Service Unavailable` | Hit the global 50 req/sec cap — slow down |
| `404` from demo backend | Make sure demo is running on port 9000 |
