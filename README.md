# URL Shortener with Click Analytics & Traffic Intelligence

A hardened, production-grade URL shortening and traffic intelligence platform built with **Spring Boot**, **PostgreSQL**, **Redis**, **Resilience4j**, and **React**. Designed with senior engineering discipline: non-blocking redirect fast paths, distributed Snowflake ID generation, cluster-wide rate limiting and anomaly quarantine, multi-destination Bayesian A/B optimization, and infrastructure as code.

[![CI Pipeline](https://github.com/RishiRaj0128/URL-Shortener-With-Click-Analytics/actions/workflows/ci.yml/badge.svg)](.github/workflows/ci.yml)
[![Verification Suite](https://img.shields.io/badge/Unit%20%26%20Integration%20Tests-165%20Passing-brightgreen)](docs/evidence/mvn_verify_full.txt)
[![Incidents & Chaos Drills](https://img.shields.io/badge/Incidents%20%26%20Chaos-Documented-orange)](INCIDENTS.md)

---

## Key Engineering Highlights

- **Decoupled Redirect Fast Path**: Separates the public HTTP 302 redirect path from the database analytics path using Redis Cache and Redis Streams.
- **Distributed Snowflake IDs**: 64-bit zero-coordination ID generation mapped to 10–11 character Base62 identifiers, eliminating sequential database locks and preventing enumeration scraping ([ADR 001](docs/adr/001-snowflake-vs-sequential-ids.md)).
- **Multi-Instance Rate Limiting & Anomaly Detection**: Continuous token bucket rate limiting implemented in Redis Lua (in-memory Bucket4j fallback); live sliding-window IP burst velocity and Median/MAD Robust Z-score spike detection ([ADR 002](docs/adr/002-redis-stream-eventual-consistency.md)).
- **Prototype Modules (Not Wired Into Live Traffic)**: `BanditRouter` (Beta-Bernoulli Thompson Sampling A/B routing, evaluated only via standalone Monte Carlo simulation in [`eval/BANDIT_REPORT.md`](eval/BANDIT_REPORT.md)), `ExplainableAnomalyClassifier` / `ClickFeatureExtractor`, and `EwmaNodeScorer` / `TrafficRouter` are implemented and unit-tested prototypes not invoked on the live redirect/consumer path.
- **Enterprise Security & SSRF Defense**: Strict HTTP/HTTPS scheme enforcement, 2048-character bounds, DNS pre-resolution blocking loopback, RFC-1918 private subnets, cloud metadata (`169.254.169.254`), and recursive redirect loops ([ADR 004](docs/adr/004-ssrf-defense-in-depth.md), [SECURITY.md](docs/SECURITY.md)). Required `JWT_SECRET` (min 32 bytes; app fails startup if unset — no hardcoded fallback or default `spring.security.user` credentials).
- **Infrastructure Templates & CI/CD**: Unvalidated Terraform AWS IaC templates (`infra/terraform/`) and ECS task definition JSON (`infra/ecs/task-definition.json`) plus GitHub Actions CI (`ci.yml`, `verify-benchmarks.yml`) and manual AWS OIDC deploy workflow (`deploy.yml`). **No live AWS deployment exists** ([DEPLOY.md](docs/DEPLOY.md)).

---

## Architecture

### System Topology & Ingestion Pipeline

```mermaid
flowchart TD
    Client([Client Browser / HTTP Client])
    Nginx[Nginx Reverse Proxy]
    
    subgraph Compose_Cluster [Docker Compose Cluster]
        App1[Spring Boot App 1]
        App2[Spring Boot App 2]
        App3[Spring Boot App 3]
    end

    subgraph Data_Tier [Data Tier Containers]
        RedisCache[(Redis 7 Cache)]
        RedisStream[(Redis Stream: clicks:stream)]
        Postgres[(PostgreSQL 15)]
    end

    Client -->|GET /shortCode| Nginx
    Nginx --> App1 & App2 & App3

    App1 -->|1. Fast Cache Read| RedisCache
    App1 -->|2. Non-blocking Event Publish| RedisStream
    App1 -.->|3. Immediate HTTP 302 Location| Client

    subgraph Consumer_Group [Async Click Analytics Consumer Group]
        WorkerThread[RedisStreamClickConsumer]
        AnomalyEngine[AnomalyDetector: Robust Z-Score & Velocity]
        RollupEngine[ClickEventProcessor]
    end

    RedisStream -->|XREADGROUP| WorkerThread
    WorkerThread --> AnomalyEngine
    AnomalyEngine -->|Quarantine Bot Burst| Postgres
    AnomalyEngine -->|Valid Traffic| RollupEngine
    RollupEngine -->|1-Min Window Upsert| Postgres
```

### Request Flow: Redirect Fast Path vs. Asynchronous Analytics

```mermaid
sequenceDiagram
    autonumber
    actor User as User Browser
    participant Controller as RedirectController
    participant Cache as Redis / Caffeine L1/L2
    participant Stream as Redis Stream Bus
    participant Consumer as Click Stream Consumer
    participant DB as PostgreSQL 15

    User->>Controller: GET /{shortCode}
    Controller->>Cache: Fetch URL mapping
    alt Cache Hit
        Cache-->>Controller: Cached original URL & metadata
    else Cache Miss
        Controller->>DB: Query URL by shortCode
        DB-->>Controller: URL entity
        Controller->>Cache: Prime cache (TTL 1h)
    end
    
    Controller->>Controller: Verify expiration & soft-delete (!isDeleted && !expired)
    Controller->>Stream: XADD stream:click:events (ClickEvent payload + traceId)
    Controller-->>User: 302 Found (Location: targetUrl)
    
    Note over Stream,Consumer: Asynchronous Event Processing (Decoupled from Redirect)
    Stream->>Consumer: XREADGROUP event batch
    Consumer->>Consumer: Evaluate Anomaly Detector & Token Deduplication
    Consumer->>DB: Batch upsert into click_rollups
    Consumer->>Stream: XACK event
```

---

## Technical Specifications

| Component | Technology | Rationale / Performance Specification |
| :--- | :--- | :--- |
| **Runtime** | Java 25 (LTS) / Spring Boot 4.1.0 | Virtual thread & container cgroup memory management |
| **Persistence** | PostgreSQL 15 (Docker Compose; unvalidated RDS Terraform template) | ACID persistence, **1-minute** time-bucketed rollups (`click_rollups`) |
| **Cache & Event Bus** | Redis 7 (Docker Compose; unvalidated ElastiCache template) | Cache-aside + Redis Streams consumer group (separate Lettuce factories: 150 ms cache / 2000 ms stream) |
| **ID Generation** | Twitter Snowflake (64-bit) | 1,024 worker nodes, 4,096 IDs/ms per node, Base62 encoded |
| **Traffic Optimization (Prototype)**| `BanditRouter` (Beta-Bernoulli Thompson Sampling) | Standalone prototype + simulation only; **not wired into live redirects** |
| **Rate Limiter** | Redis Continuous Token Bucket | Atomic continuous replenishment via Redis Lua script (in-memory Bucket4j fallback) |
| **Resilience** | Resilience4j Circuit Breakers | `redisCache` trips at 50% failure / 70% slow calls (>600 ms, sliding window 30, min 20 calls), fails fast to PostgreSQL |
| **Observability** | Micrometer, Prometheus & Grafana | W3C distributed tracing (`traceparent`), MDC log correlation, 4 alert rules, 5 dashboard panels |
| **Infrastructure** | Docker Compose + Nginx + unvalidated Terraform HCL | Local 3-node Compose cluster; AWS Terraform/ECS templates exist but are **not deployed** |

---

## Verification & Project Artifacts

Every claim in this repository is accompanied by concrete, reproducible evidence:
- **[INCIDENTS.md](INCIDENTS.md)**: Production-style post-mortem incident logs for simulated failures (Redis socket timeout, consumer crash, bot bursts).
- **[CHANGES.md](CHANGES.md)**: PR-style incremental change log for Phases 1 through 8.
- **[docs/SECURITY.md](docs/SECURITY.md)**: Security policy, SSRF threat model, and cryptographic IP pseudonymization specs.
- **[docs/DEPLOY.md](docs/DEPLOY.md)**: Complete deployment runbook and Terraform AWS provisioning guide.
- **[docs/adr/](docs/adr/)**: Architectural Decision Records (Snowflake IDs, Redis Streams, Thompson Sampling, SSRF).

## Setup and Installation

### Prerequisites

- Java 25 (matches `backend/pom.xml`; `JWT_SECRET` env var >= 32 bytes required at startup)
- Maven 3.9+
- Docker Desktop / Engine (for Compose & Testcontainers integration tests)
- PostgreSQL 15+ & Redis 7+ (if running outside Docker)
- Node.js 20+ (for frontend & evaluation scripts)
- Git

> **Testcontainers + Docker Engine 29+ Note:** `backend/pom.xml` pins `org.testcontainers:junit-jupiter:1.19.7`, whose bundled `docker-java` defaults to an older API version rejected by Docker Engine 29+ (min API `1.40`). Run the full suite locally with:
> ```bash
> DOCKER_API_VERSION=1.44 mvn -f backend/pom.xml verify -Dapi.version=1.44 --batch-mode
> ```
> Verified result (`docs/evidence/mvn_verify_full.txt`): **165 run, 165 passed, 0 failures, 0 errors, 0 skipped** (`158` Surefire + `7` Failsafe ITs). Neither `.github/workflows/ci.yml` nor `.github/workflows/verify-benchmarks.yml` currently sets `DOCKER_API_VERSION=1.44` / `-Dapi.version=1.44`, so CI on `ubuntu-latest` may fail or skip Testcontainers tests if the runner upgrades to Docker Engine 29+.

### Backend Setup

1. **Clone the repository**
   ```bash
   git clone <repository-url>
   cd url-shortener-service/backend
   ```

2. **Configure environment variables**
   ```bash
   cp .env.example .env
   # Edit .env with your configuration
   ```

3. **Start PostgreSQL and Redis**
   ```bash
   # Using Docker
   docker run -d -p 5432:5432 -e POSTGRES_DB=url_shortener postgres:15
   docker run -d -p 6379:6379 redis:7
   ```

4. **Build the project**
   ```bash
   mvn clean package
   ```

5. **Run the application**
   ```bash
   mvn spring-boot:run
   ```

   Or run the JAR directly:
   ```bash
   java -jar target/url-shortener-service-1.0.0.jar
   ```

   The API will be available at `http://localhost:8080`

### Frontend Setup

1. **Navigate to frontend directory**
   ```bash
   cd ../frontend
   ```

2. **Install dependencies**
   ```bash
   npm install
   ```

3. **Configure API endpoint**
   Create `.env.local`:
   ```bash
   VITE_API_URL=http://localhost:8080
   ```

4. **Start development server**
   ```bash
   npm run dev
   ```

   The UI will be available at `http://localhost:5173`

## Environment Configuration

### Backend (application.yml)

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/url_shortener
    username: postgres
    password: postgres
    driver-class-name: org.postgresql.Driver
  
  redis:
    host: localhost
    port: 6379
  
  jpa:
    hibernate:
      ddl-auto: validate  # Use Flyway for migrations

app:
  jwt:
    secret: your-secret-key-min-256-bits
    expiration: 86400000  # 24 hours
  
  short-code:
    length: 6
  
  rate-limiting:
    enabled: true
    requests-per-minute: 60
```

### Frontend (.env.example)

```bash
VITE_API_URL=http://localhost:8080
VITE_APP_NAME=URL Shortener
```

## Database Migrations

Flyway manages schema versions. Migrations are located in `backend/src/main/resources/db/migration/`.

### Schema

**users table**
- `id` (BIGSERIAL): Primary key
- `email` (VARCHAR 255, UNIQUE): User's email
- `password_hash` (VARCHAR 255): BCrypt-hashed password
- `created_at`, `updated_at`: Timestamps

**urls table**
- `id` (BIGSERIAL): Primary key
- `user_id` (BIGINT, FK): Reference to users
- `original_url` (TEXT): The long URL
- `short_code` (VARCHAR 20, UNIQUE): Base62-encoded short code
- `created_at`, `updated_at`: Timestamps

**clicks table**
- `id` (BIGSERIAL): Primary key
- `url_id` (BIGINT, FK): Reference to urls
- `timestamp` (TIMESTAMP): When the click occurred
- `device_type` (VARCHAR 50): mobile/tablet/desktop
- `browser` (VARCHAR 100): Chrome, Firefox, Safari, etc.
- `os` (VARCHAR 100): Windows, macOS, iOS, Android, etc.
- `referrer` (TEXT): HTTP Referer header
- `country` (VARCHAR 2): ISO 3166-1 alpha-2
- `city` (VARCHAR 100): City name
- `ip_hash` (VARCHAR 64): SHA-256 hash of client IP

## API Endpoints

### Authentication

```bash
POST /api/auth/signup
Content-Type: application/json

{
  "email": "user@example.com",
  "password": "password123"
}

Response (201):
{
  "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
  "email": "user@example.com",
  "userId": 1
}
```

```bash
POST /api/auth/login
Content-Type: application/json

{
  "email": "user@example.com",
  "password": "password123"
}

Response (200):
{
  "token": "...",
  "email": "user@example.com",
  "userId": 1
}
```

### URL Shortening

```bash
POST /api/shorten
Authorization: Bearer <token>
Content-Type: application/json

{
  "url": "https://www.example.com/very/long/url/path"
}

Response (201):
{
  "shortCode": "abc123",
  "shortUrl": "http://localhost:8080/abc123",
  "originalUrl": "https://www.example.com/very/long/url/path",
  "qrCodeBase64": "data:image/png;base64,iVBORw0KGg..."
}
```

### List User's URLs

```bash
GET /api/urls
Authorization: Bearer <token>

Response (200):
[
  {
    "id": 1,
    "shortCode": "abc123",
    "originalUrl": "https://www.example.com/...",
    "createdAt": "2024-01-15T10:30:00",
    "clickCount": 42
  },
  ...
]
```

### Redirect

```bash
GET /{shortCode}

# Note: The redirect endpoint has no per-IP rate limit (rate limiting covers POST /api/shorten only).
# Abuse and high-velocity scrapers are detected downstream by the asynchronous anomaly detector.

Response (302):
Location: https://www.example.com/very/long/url/path
```

### Analytics

```bash
GET /api/analytics/{shortCode}
Authorization: Bearer <token>

Response (200):
{
  "shortCode": "abc123",
  "originalUrl": "https://www.example.com/...",
  "totalClicks": 150,
  "clicksByCountry": {
    "US": 80,
    "GB": 30,
    "CA": 20,
    ...
  },
  "clicksByBrowser": {
    "Chrome": 100,
    "Firefox": 30,
    "Safari": 20
  },
  "clicksByDeviceType": {
    "mobile": 80,
    "desktop": 60,
    "tablet": 10
  },
  "clicksByOS": {
    "Android": 60,
    "Windows": 50,
    "iOS": 20,
    "macOS": 20
  },
  "clicksOverTime": [
    { "date": "2024-01-15", "clicks": 10 },
    { "date": "2024-01-16", "clicks": 15 },
    ...
  ]
}
```

### Delete URL

```bash
DELETE /api/urls/{shortCode}
Authorization: Bearer <token>

Response (204): No Content
```

## Deployment

### Backend on Render

1. Create a Render account
2. Create a new PostgreSQL database
3. Create a new Upstash Redis database
4. Create a new Web Service:
   - Build command: `mvn clean package`
   - Start command: `java -jar target/url-shortener-service-1.0.0.jar`
   - Environment variables:
     ```
     DB_HOST=<render-postgres-host>
     DB_PORT=5432
     DB_NAME=url_shortener
     DB_USER=<postgres-user>
     DB_PASSWORD=<postgres-password>
     REDIS_HOST=<upstash-redis-host>
     REDIS_PORT=<upstash-redis-port>
     REDIS_PASSWORD=<upstash-redis-password>
     JWT_SECRET=<generate-secure-secret>
     ```

### Frontend on Netlify

1. Create a Netlify account
2. Connect your GitHub repository
3. Configure build settings:
   - Build command: `npm run build`
   - Publish directory: `dist`
4. Set environment variable:
   ```
   VITE_API_URL=https://<your-backend-domain>
   ```

## Performance Considerations

### Caching Strategy

- **Cache-Aside Pattern**: Check Redis first, fall back to PostgreSQL
- **TTL**: 1 hour (configurable)
- **Invalidation**: Manual via @CacheEvict on URL updates/deletions
- **Expected Performance**:
  - Redis hit: < 5ms
  - PostgreSQL hit: 10-50ms
  - Target cache hit ratio: 95%+ in production

### Short Code Generation
 
- **64-bit Snowflake ID + Base62 Encoding**: Produces 10 to 11 alphanumeric characters across a 69.7-year lifespan from custom epoch `2026-01-01T00:00:00Z`.
- **Collision-Free by Construction**: Zero collisions by mathematical construction. Uniqueness is guaranteed by coordinating 41 timestamp bits, 10 worker node bits (up to 1,024 cluster nodes), and 12 sequence bits (4,096 IDs/ms/node), followed by a deterministic Base62 bijection. Full length is preserved without truncation.
- **Scalability**: Supports up to 4.096 million unique IDs per second per node without database lock contention or sequential roundtrips.

### Analytics Queries

- Indexed on `url_id`, `timestamp`, `country` for fast aggregation
- Queries grouped by day/hour for dashboard
- Consider materialized views for high-volume analytics

### Async Click Logging

- Click logging doesn't block redirect response
- Geolocation lookup happens in background
- Thread pool: 2-10 threads configurable
- Best-effort logging; failures don't affect user experience

### Rate Limiting

- Token bucket algorithm (Bucket4j)
- In-memory storage (suitable for single instance)
- For distributed systems, consider Redis-backed rate limiter

## Development

### Running Tests

```bash
# Unit tests
mvn test

# Integration tests
mvn test -Dtest=UrlShortenerIntegrationTest

# Test coverage
mvn jacoco:report
```

### Code Structure

```
backend/
├── src/main/java/com/urlshortener/
│   ├── UrlShortenerApplication.java
│   ├── config/                    # Spring configurations
│   ├── controller/                # REST endpoints
│   ├── service/                   # Business logic
│   ├── repository/                # Data access (JPA)
│   ├── entity/                    # JPA entities
│   ├── dto/                       # Request/response DTOs
│   ├── security/                  # JWT authentication
│   ├── exception/                 # Exception handling
│   └── util/                      # Utilities
├── src/main/resources/
│   ├── application.yml            # Spring configuration
│   └── db/migration/              # Flyway migrations
└── src/test/java/
    └── com/urlshortener/
        ├── util/                  # Unit tests
        ├── service/               # Service tests
        └── integration/           # Integration tests
```

### Key Design Patterns

1. **Layered Architecture**: Controller → Service → Repository
2. **Constructor Injection**: Per Spring best practices (no field injection)
3. **DTOs**: Never expose JPA entities in API responses
4. **Cache-Aside Pattern**: For Redis integration
5. **Async Tasks**: For non-blocking click logging
6. **Global Exception Handler**: @ControllerAdvice for consistent error responses

### Production Checklist

- [ ] Set strong `JWT_SECRET` (256+ bits)
- [ ] Enable HTTPS/TLS on all endpoints
- [ ] Configure rate limiting appropriately
- [ ] Set up database backups
- [ ] Monitor Redis memory usage
- [ ] Enable logging and log aggregation
- [ ] Set up alerts for errors and performance
- [ ] Use read replicas for PostgreSQL at scale
- [ ] Consider CDN for frontend
- [ ] Test disaster recovery procedures

---

## Traffic Intelligence & Reliability

This system is engineered to showcase core Data Science and Infrastructure patterns (targeting high-scale payment gateways like Juspay): **distributed-safe ID generation, explicit cache-aside resilience, decoupled async pipelines, real-time statistical anomaly detection, and self-healing systems.**

```
┌───────────────────────────────────────────────────────────────────────────┐
│                      Intelligent Ingress Layer                            │
│                 (Health-Aware Dynamic Traffic Router)                     │
└─────────────────────────────────────┬─────────────────────────────────────┘
                                      │
                                      ▼
┌───────────────────────────────────────────────────────────────────────────┐
│                       Redirect Node (Fast Path)                           │
│  ┌───────────────────────┐   ┌───────────────────┐   ┌─────────────────┐  │
│  │ Snowflake ID Gen      │   │ Token Bucket      │   │ Resilience4j    │  │
│  │ (64-bit Zero-Coord)   │   │ (Greedy Refill)   │   │ Circuit Breaker │  │
│  └───────────────────────┘   └───────────────────┘   └────────┬────────┘  │
│                                                               │           │
│                           Redis Cache-Aside ◄─────────────────┘           │
│                           (Miss Fallback to PostgreSQL)                   │
└─────────────────────────────────────┬─────────────────────────────────────┘
                                      │ Non-blocking ClickEvent dispatch
                                      ▼ (< 5 us, 0 DB dependencies)
┌───────────────────────────────────────────────────────────────────────────┐
│                   Async Intelligence Pipeline & Rollups                   │
│                                                                           │
│   ┌────────────────────────┐         ┌───────────────────────────────┐    │
│   │ ClickEventChannel      │────────►│ ClickEventConsumer            │    │
│   │ (Bounded 50k Buffer)   │         │ (Idempotency Gate: event_id)  │    │
│   └────────────────────────┘         └───────────────┬───────────────┘    │
│                                                      │                    │
│                                                      ▼                    │
│                                      ┌───────────────────────────────┐    │
│                                      │ AnomalyDetector               │    │
│                                      │ ├─ IP Velocity Heuristic      │    │
│                                      │ └─ Rolling Z-Score (3σ Spike) │    │
│                                      └───────────────┬───────────────┘    │
│                                                      │                    │
│                         ┌────────────────────────────┴─────────────┐      │
│                         ▼                                          ▼      │
│               ┌───────────────────┐                      ┌────────────────┐
│               │ click_rollups     │                      │ anomaly_logs   │
│               │ (1-min aggregates)│                      │ (audit trail)  │
│               └───────────────────┘                      └────────────────┘
└───────────────────────────────────────────────────────────────────────────┘
```

### 1. Distributed-Safe Snowflake ID Generation (Collision-Free by Construction)
- **Problem**: Centralized database sequences require network roundtrips and lock coordination. Hash-based generators (MD5/SHA) suffer from birthday-paradox collisions when truncated.
- **Solution**: 64-bit Snowflake IDs encoded into 10–11 character Base62 strings:
  - `1 sign bit`: 0 (guarantees positive 64-bit integer)
  - `41 timestamp bits`: Milliseconds elapsed since custom epoch `2026-01-01T00:00:00Z` (~69.7 years lifespan)
  - `10 worker node bits`: Supports up to 1,024 independent worker nodes (`0 - 1023`)
  - `12 sequence bits`: Supports 4,096 IDs per millisecond per worker node (up to **4.096M IDs/sec/node**)
- **Collision-Free by Construction**: Unlike hash functions which map unbounded inputs into finite digests (risking hash collisions), Snowflake IDs are structured bitfields where every millisecond, node, and sequence number occupies a distinct coordinate. The Base62 encoder is a pure mathematical bijection, ensuring zero collisions without database coordination or checks.
- **Length Behavior**: 64-bit Snowflake IDs evaluate to magnitudes of $\sim 10^{17}$, which encode to 10–11 Base62 characters ($62^9 \approx 1.35 \times 10^{16}$, $62^{10} \approx 8.39 \times 10^{17}$). Truncating to 6 characters would discard timestamp/worker bits and induce collisions; the full Base62 encoding is strictly preserved.
- **Collision Test**: Verified across 16 concurrent worker threads generating **56,000 IDs** with **0 collisions** (`SnowflakeIdGeneratorTest`).

### 2. Hardened Cache-Aside & Token-Bucket Rate Limiting
- **Cache-Aside Pattern**:
  1. Redirect checks Redis cache `urls:{shortCode}`.
  2. Cache hit: returns target URL immediately from cache.
  3. Cache miss: queries PostgreSQL via JPA, populates Redis with 1-hour TTL, and returns.
- **Cache Invalidation on Mutation**: Explicit `@CacheEvict(value = "urls", key = "#shortCode")` on both `deleteUrl` and `updateUrl` ensures zero stale-read window when link destinations change.
- **Continuous Token Bucket Rate Limiting**:
  - Configured with `Refill.greedy(requestsPerMinute, Duration.ofMinutes(1))` in Bucket4j.
  - Continuously replenishes tokens at steady rate (1 token / sec at 60 RPM), explicitly eliminating the **"burst-doubling" vulnerability** inherent in naive fixed-window counters where clients can send 2x capacity across window boundaries.

#### End-to-End Measured Benchmark Results (k6 Load Test)

> **Hardware Specifications & Test Environment:**
> - **CPU**: 12th Gen Intel(R) Core(TM) i5-12450H (8 Cores / 12 Logical Processors @ 2.50GHz)
> - **Retired Mock Figures:** Former headline numbers (`1.49 ms` warm, `2.70 ms` cold, `1.47 ms` mixed, `1.46 ms` Redis-slowed, and mock failover `15,000+` / `66,579` reqs) targeted a local Node.js mock server on port `8089` (with 100% 404s on cold raw) and are formally **RETIRED** in [`bench/results/retired/RETIRED_MANIFEST.md`](bench/results/retired/RETIRED_MANIFEST.md).
> - **Fresh Verified Live Cluster Runs (2026-12-30, `docs/evidence/k6_2026-12-30/summary.json`):** Executed inside an isolated Docker Compose network (`sre_audit_tmp_default`, 3 Spring Boot nodes `1.5 CPU/1024M` each + Postgres + Redis + Nginx `max_fails=2 fail_timeout=5s`, `proxy_connect_timeout=500ms`) via `grafana/k6:latest` targeting `http://router:8080`. **Do not claim stable 100 or 200 RPS** — 5 of 9 runs failed thresholds, and the root cause of early/transient degradation remains **`UNCONFIRMED`** (consistent with INC-005).

| Run Order & Setting | Warm-Up Method | Sample Window | Reqs | 302 / Fail | Fail Rate | Dropped Iters | p50 (ms) | p95 (ms) | p99 (ms) | Exit | Failed Thresholds |
| :--- | :--- | :--- | --: | --: | --: | --: | --: | --: | --: | :-: | :--- |
| 1. `redirect_warm.js` @ 200 RPS (rep 1) | `setup()` 1 GET × 3 keys | 15s (`maxVUs=150`, `timeout=3s`) | 862 | 277 / 582 | **67.5%** | 2,142 | 2,999.19 | 3,011.00 | 3,068.04 | **99** | `http_req_failed: rate<0.02`, `p(95)<50` |
| 2. `redirect_warm.js` @ 200 RPS (rep 2) | `setup()` 1 GET × 3 keys | 15s (`maxVUs=150`, `timeout=3s`) | 1,958 | 1,613 / 342 | **17.5%** | 1,046 | 649.14 | 3,001.40 | 3,006.76 | **99** | `http_req_failed: rate<0.02`, `p(95)<50` |
| 3. `redirect_warm.js` @ 200 RPS (rep 3) | `setup()` 1 GET × 3 keys | 15s (`maxVUs=150`, `timeout=3s`) | 1,357 | 815 / 539 | **39.7%** | 1,647 | 1,842.55 | 3,058.67 | 3,159.88 | **99** | `http_req_failed: rate<0.02`, `p(95)<50` |
| 4. `k6_in_network_repeatability.js` @ 100 RPS (rep 1) | 15s discarded warm-up | 60s (`maxVUs=1000`) | 1,773 | 189 / 1,584 | **68.6%** | 4,360 | 1,144.86 | 9,583.44 | 12,601.99 | **99** | `http_req_failed: rate<0.01` |
| 5. `k6_in_network_repeatability.js` @ 100 RPS (rep 2) | 15s discarded warm-up | 60s (`maxVUs=1000`) | 5,412 | 4,934 / 478 | **20.2%** | 1,129 | 88.51 | 3,834.86 | 4,982.29 | **99** | `http_req_failed: rate<0.01` |
| 6. `k6_in_network_repeatability.js` @ 100 RPS (rep 3) | 15s discarded warm-up | 60s (`maxVUs=1000`) | 6,001 | 6,001 / 0 | 0.0% | 0 | 8.84 | 81.34 | 224.28 | 0 | *(none)* |
| 7. `k6_in_network_repeatability.js` @ 200 RPS (rep 1) | 15s discarded warm-up | 60s (`maxVUs=1000`) | 12,001 | 12,001 / 0 | 0.0% | 0 | 5.40 | 64.85 | 157.37 | 0 | *(none)* |
| 8. `k6_in_network_repeatability.js` @ 200 RPS (rep 2) | 15s discarded warm-up | 60s (`maxVUs=1000`) | 12,001 | 12,001 / 0 | 0.0% | 0 | 2.40 | 14.18 | 42.16 | 0 | *(none)* |
| 9. `k6_in_network_repeatability.js` @ 200 RPS (rep 3) | 15s discarded warm-up | 60s (`maxVUs=1000`) | 12,001 | 12,001 / 0 | 0.0% | 0 | 3.21 | 60.61 | 277.18 | 0 | *(none)* |

### What is Real vs. Simplified

| Component | Current Implementation (Defensible Stand-In) | Real Production System (Billions of Events) |
| :--- | :--- | :--- |
| **Event Streaming Log** | Single-node Redis Streams (`clicks:stream`) with Consumer Groups (`XREADGROUP`, `XACK`, `XPENDING`) | Distributed, multi-partition broker (Apache Kafka / AWS Kinesis) with partition keys hashed by `short_code` |
| **Analytics Storage** | PostgreSQL time-bucketed rollups (`click_rollups`) & `processed_events` unique constraint (single instance) | Distributed columnar OLAP database (ClickHouse / Apache Pinot / Snowflake) with materialized aggregations |
| **Deduplication Store** | Redis `SET NX` (24h TTL) + PostgreSQL `processed_events` table constraint | Distributed Bloom filters + distributed RocksDB / Redis cluster dedup window |
| **Database Tier** | Single-instance PostgreSQL with Flyway versioned migrations | Multi-region active-passive or distributed relational database (CockroachDB / AWS Aurora PostgreSQL) |
| **Cache Tier** | Single Redis instance with Resilience4j circuit breaker fallback | Multi-node Redis Cluster with Sentinel failover and cross-zone read replicas |
| **Cluster Topology & Routing** | Containerized 3-node cluster orchestrated via `docker-compose.yml` (3 app nodes + Nginx static upstream with passive health checks + Redis + Postgres); Nginx OSS uses passive TCP retry (`max_fails=2 fail_timeout=5s`, `proxy_connect_timeout=500ms`); in-process `TrafficRouter` is a prototype | Kubernetes ingress / Service Mesh (Envoy / Istio) with automated pod autoscaling and eBPF network routing |
| **Gateway / Link Routing (MAB)** | In-process Multi-Armed Bandit (`BanditRouter` with Thompson Sampling Beta-Bernoulli + $\epsilon$-Greedy) & EWMA node scoring (`EwmaNodeScorer`) | Distributed Contextual Bandits (LinUCB / Deep RL) with real-time bank gateway telemetry and cross-merchant priors |
| **Anomaly Detection Model** | Real-time Median + MAD Robust Z-Score ($Z = 0.6745 \times \frac{x - \text{median}}{\text{MAD}}$) with cold-start guard (30 samples) & step-change re-baselining (30 buckets) | Streaming feature stores + distributed Isolation Forest / Seasonal ARIMA / streaming Prophet models |
| **Traffic Generation** | Deterministic synthetic traffic generators & k6 load suites | Real multi-million consumer traffic across payment redirect gateways |

### 4. Real-Time Hardened Anomaly Detection & Multi-Dimensional Explainability Engine
- **Anti-Bot Velocity Tripwire**:
  - Tracks client IP request velocity per short code within a 10-second sliding window.
  - Breaches exceeding threshold (> 15 req / 10s) are flagged as `BOT_BURST_VELOCITY`.
  - Quarantined: Bot clicks increment `bot_clicks` instead of legitimate clicks and are logged to `click_anomaly_logs` with anonymized SHA-256 IP hashes. Audit trail is strictly preserved.
- **Robust Rolling Z-Score Spike Detector (Median + MAD)**:
  - Replaces fragile mean ($\mu$) and standard deviation ($\sigma$) with **Median Absolute Deviation (MAD)**:
    $$\text{Robust } Z = 0.6745 \times \frac{x - \text{median}}{\text{MAD}}$$
  - **Why Median + MAD beats Mean + StdDev**: A single extreme spike or bot burst dramatically inflates the sample mean and standard deviation $\sigma$. This inflates the acceptance band ($\mu \pm 3\sigma$) and creates a "masking effect" that blinds the detector to subsequent attacks. The Median and MAD have a breakdown point of 50% (can tolerate up to 50% outliers before the estimator corrupts), compared to 0% for mean and standard deviation.
  - **Cold-Start Guard**: If a short code has fewer than 30 samples (`minSampleCount = 30`), statistical alerts are suppressed with label `INSUFFICIENT_DATA`. This eliminates premature false positives during new link launches.
  - **Poisoning Resistance & Quarantining**: Buckets flagged as anomalies are strictly quarantined and **excluded** from the rolling baseline deque (`historyTracker`). This prevents burst attacks from maliciously expanding future normal thresholds.
    - *Honest Defense / Limitation*: A patient adversary performing an ultra-slow ramp (gradually stepping up click rate just below the 3-sigma boundary over hours) can still slowly shift the baseline. Documenting this tradeoff demonstrates real-world ML/statistical defense awareness.
  - **Division-by-Zero Floor**: If traffic is perfectly flat (all samples identical, $\text{MAD} = 0$), MAD is explicitly floored at `madFloor = 1.0` (configurable), guaranteeing finite, non-NaN Z-scores.
  - **Legitimate Step-Change Re-baselining**: If a link legitimately goes viral (e.g. TV promo or Superbowl ad), alerting indefinitely as a spike is undesirable. If elevated volume persists continuously across $N$ consecutive buckets (`stepChangeRebaselineBuckets = 30`, representing 30 consecutive minutes in 1-min rollups), the detector acknowledges the new traffic level as legitimate, flushes the old baseline, and re-baselines to the new normal volume.
- **Multi-Dimensional Feature Extraction (`ClickFeatureExtractor`)**:
  - Extracts 5 core behavioural dimensions across sliding windows without heavy external ML dependencies:
    1. **Shannon IP Entropy**: $H(\text{IP}) = -\sum p_i \log_2 p_i$. Single-IP bursts collapse entropy to $0.0$ bits; diverse human traffic exhibits $3.5 - 5.0$ bits.
    2. **User-Agent Entropy**: $H(\text{UA}) = -\sum p_i \log_2 p_i$. Distributed botnets utilizing identical scraped headers exhibit $H(\text{UA}) \to 0$ across multiple IPs.
    3. **Inter-Arrival Timing Jitter**: Coefficient of Variation $CV = \frac{\sigma_{\Delta t}}{\mu_{\Delta t}}$. Human traffic follows Poisson arrivals ($CV \ge 0.60$); programmatic machine loops exhibit $CV < 0.15$.
    4. **Max IP Concentration Ratio**: Ratio of dominant IP volume to total traffic window ($\frac{\max c_i}{N}$).
    5. **Robust Z-Score**: Evaluated against historical Median + MAD rolling baselines.
- **Explainable Anomaly Classifier (`ExplainableAnomalyClassifier`) — PROTOTYPE (Not Wired Into Live Traffic)**:
  - Unit-tested rule-based classifier (`ClickFeatureExtractorTest`: 3, `ExplainableAnomalyClassifierTest`: 4) only reachable via `AnomalyDetector.evaluateWindowMultiDimensional()`, which has **no callers** in `backend/src/main/`.
  - Outputs human-readable attribution rules distinguishing single-IP bursts, distributed botnets, and legitimate viral surges.
- **Standalone Synthetic Evaluation ([`eval/ANOMALY_DETECTION_REPORT.md`](eval/ANOMALY_DETECTION_REPORT.md))**:
  - Node.js rule simulator (`eval/generate_synthetic_traffic.mjs`; does **not** invoke the Java classifier), 4,350 events/seed across 10 held-out seeds (Seeds 6–15; calibrated on Seeds 1–5):
    - `BOT_BURST`: Precision **99.8 ± 0.5%**, Recall **80.3 ± 3.1%**, F1 **0.890 ± 0.019** (delay `170 ± 12 ms`).
    - `SCANNER`: Precision **89.1 ± 1.0%**, Recall **100.0 ± 0.0%**, F1 **0.943 ± 0.006** (delay `406 ± 28 ms`).
    - `NORMAL`: F1 **0.885 ± 0.009**; `LEGIT_SURGE`: F1 **0.857 ± 0.021**.
    - **Documented Failures:** `SLOW_DRIP_BOTNET` F1 **0.000** and `ADVERSARIAL_EVASIVE` F1 **0.000** (**0% recall**).

### 5. Self-Healing Systems & Intelligent Traffic Routing
- **Resilience4j Circuit Breakers**:
  - `redisCache` breaker monitors Redis response times and failures (`failureRateThreshold=50%`, `slowCallRateThreshold=70%`, `slowCallDurationThreshold=600ms`, `slidingWindowSize=30`, `minimumNumberOfCalls=20`, `waitDurationInOpenState=5s`).
  - When Redis slows or fails, the breaker trips to `OPEN` and immediately fails fast to PostgreSQL fallback without stalling incoming servlet threads.
  - Automatically heals back to `CLOSED` after probing in `HALF_OPEN`.
- **Intelligent Traffic Routing & Load Balancing (`TrafficRouter`)**:
  - **EWMA Node Scorer (`EwmaNodeScorer`)**: Tracks per-node smoothed latency and error rate via Exponentially Weighted Moving Average:
    $$\text{EWMA}_t = \alpha \cdot \text{measurement} + (1 - \alpha) \cdot \text{EWMA}_{t-1}$$
    Applies heavy penalties to nodes exhibiting elevated error rates, routing traffic proportionally via weighted random selection (roulette wheel).
  - **Gradual Failover Decay Schedule**: Instead of a knife-edge binary flip that shocks other nodes, traffic share decays progressively upon degradation:
    - 0 probe failures: $100\%$ capacity.
    - 1 probe failure: $50\%$ traffic share (preemptive shedding).
    - 2 consecutive failures: $0\%$ (quarantined to probe-only).
  - **Slow-Start Warm-up Ramp**: Solves the **Cold JVM Problem** (cold JIT compiler, empty local caches, unprimed pools). When an unhealthy node recovers, sending 100% traffic immediately triggers CPU spikes and immediate re-tripping into failure. Recovered nodes enter a slow-start ramp:
    $$\text{Stage 1: } 10\% \longrightarrow \text{Stage 2: } 25\% \longrightarrow \text{Stage 3: } 50\% \longrightarrow \text{Stage 4: } 100\%$$
- **Multi-Armed Bandit Routing (`BanditRouter`) — PROTOTYPE (Not Wired Into Live Traffic)**:
  - Standalone prototype exposing only read-only `GET /api/system/routing/bandit*` endpoints; nothing in `backend/src/main/` calls `registerDestination()`, `selectDestination()`, or `recordConversion()`. Unit tested (`BanditRouterTest`: 5).
  - **Thompson Sampling (Bayesian Beta-Bernoulli)**: Maintains Beta posterior $\text{Beta}(\alpha_i, \beta_i)$ per variant using Marsaglia & Tsang Gamma variates.
  - **Standalone 50-Seed Monte Carlo Simulation (2,000 trials/seed in [`eval/BANDIT_REPORT.md`](eval/BANDIT_REPORT.md); JS simulator does not call Java `BanditRouter`)**:
    - **Thompson Sampling**: **96.95 ± 2.1%** optimal variant allocation, **84.62 ± 0.69%** conversion rate, **11.7 ± 6.94** cumulative regret.
    - **Epsilon-Greedy ($\epsilon=0.10$)**: **91.01 ± 5.29%** optimal variant allocation, **82.96 ± 1.31%** conversion rate, **40.99 ± 16.42** cumulative regret.
    - **Uniform Random (Baseline)**: **33.31 ± 1.12%** optimal variant allocation, **68.72 ± 0.98%** conversion rate, **332.81 ± 6.61** cumulative regret (**96.5% lower regret in simulation**).
- **Multi-Node Cluster Setup (Docker Compose)**:
  - **Cluster Architecture**: Orchestrated via [`docker-compose.yml`](docker-compose.yml) running 3 app replicas (ports: `8081, 8082, 8083`, distinct Snowflake worker IDs: `1, 2, 3`, required `JWT_SECRET`), Redis, Postgres, and Nginx reverse proxy ([`router/nginx.conf`](router/nginx.conf)).
  - **Passive Health Checking**: Nginx OSS passive TCP error detection (`max_fails=2 fail_timeout=5s`) and upstream retry (`proxy_next_upstream error timeout invalid_header http_500 http_502 http_503 http_504`, `proxy_connect_timeout=500ms`).
  - **Retired Mock Failover Numbers**: Earlier "0.00% error rate across 15,000+ / 66,579 failover requests" targeted the retired Node.js mock on port `8089` (see [`INCIDENTS.md`](INCIDENTS.md#L153) and [`RETIRED_MANIFEST.md`](bench/results/retired/RETIRED_MANIFEST.md)).
  - **Snowflake Worker ID Uniqueness**: 56,000 IDs across 16 concurrent threads in Java (`SnowflakeIdGeneratorTest`: 0 collisions) and 10,000 IDs in an in-process 3-node JS simulation (`docs/evidence/node_snowflake_cluster.txt`: 0 collisions).
- **Architecture Boundary: Ingress Routing vs Experimental In-Process Routing**:
  - In Compose deployments, ingress reverse proxying is handled statically by Nginx.
  - The in-process [`TrafficRouter.java`](backend/src/main/java/com/urlshortener/routing/TrafficRouter.java) and [`EwmaNodeScorer.java`](backend/src/main/java/com/urlshortener/routing/EwmaNodeScorer.java) are prototypes for client-side adaptive load balancing (documented in [`docs/experiments/EWMA_NODE_SCORING.md`](docs/experiments/EWMA_NODE_SCORING.md)).

### 6. The Systems Tradeoff: Eventual vs Strong Consistency (Interview Story)
> **Key Architecture Interview Discussion Point:**
>
> In this URL shortener analytics pipeline, we deliberately chose **Eventual Consistency over Strong Consistency**:
> - **The Decision**: Redirect availability and low response latency are mission-critical. A user clicking a link must never wait for database writes, geolocation lookups, or analytical rollups. If click counts take 2 seconds to reflect on the analytics dashboard, user experience is unaffected.
> - **Contrast with Payments Engineering**: In a payments transaction pipeline (e.g. Juspay / UPI ledger), the exact opposite tradeoff is mandatory: **Consistency over Availability (CP)**. Account balances, double-spend prevention, and state transitions require strict serializability, distributed locks, and synchronous idempotency keys. Sacrificing consistency in payments causes financial loss; sacrificing immediate consistency in click tracking yields a 100x throughput boost.
>
> Being able to justify and defend both ends of the CAP theorem based on domain requirements is a hallmark of senior infrastructure engineering.

### 7. Failure Injection Drills & INCIDENTS.md
The four induced failure scenarios are formally documented in [`INCIDENTS.md`](./INCIDENTS.md):
1. **INC-001**: Redis Cache Latency Spike & Circuit Breaker Trip (DB Fallback < 5ms).
2. **INC-002**: Queue Consumer Death & Backlog Drain (Zero event loss on restart).
3. **INC-003**: Coordinated Bot Velocity Attack (Quarantined to audit log).
4. **INC-004**: Multi-Node Failover & Connect Timeout Tuning (initial 19 timeouts on live cluster; 66,579-request 0%-error rerun targeted retired port `8089` mock — see [`INCIDENTS.md`](INCIDENTS.md#L150-L155)).

---

## Performance Benchmarks & Capacity Headroom Knee

All performance benchmarks are executed via k6 open-loop constant arrival rates and codified under [`bench/`](./bench/):
- **Cache Value Proposition**: The true engineering value of caching is **database connection pool protection and capacity headroom**:
- **Latency & Capacity Range Disclosures**:
  - The cold PostgreSQL path hits its **capacity knee at 100 – 200 RPS** as the 10-connection pool per node saturates under concurrent acquisition queuing `[MEASURED: bench/results/cold_saturation_raw.json]`.
  - The warm Redis cache path hits its **capacity knee at 150 – 200 RPS** (last completely clean rate: 150 RPS with p99 11.24 ms, 0 drops; first dirty rate: 200 RPS with p99 stretching to 50.93 ms and transient Lettuce timeouts) `[MEASURED: bench/results/repeatability_summary.json]`.
  - In-network container-to-container connection overhead is sub-millisecond: `http_req_blocked` median is **0.009 ms** (p95: **0.028 ms**) and `http_req_connecting` median is **0.000 ms** (p95: **0.000 ms**) `[MEASURED: bench/results/rep_100rps_run_1.json]`. (The earlier "~14 ms DNS + ~15 ms connect" was an artifact of Windows Docker Desktop host port-forwarding and is not present in-network).
  - **Do not claim stable 100 or 200 RPS**: the 2026-12-30 live reruns above had 5 of 9 runs fail thresholds (including early 100 RPS runs) with root cause **`UNCONFIRMED`**.
  - Previous claims regarding mock-based runs (cold 1.03x, breaker 1.62/9.3 ms, 876 RPS clean saturation, 66,000 failover requests) targeted a local test-harness mock on port 8089 and are formally RETIRED in [`bench/results/retired/RETIRED_MANIFEST.md`](./bench/results/retired/RETIRED_MANIFEST.md).
- **Anomaly Detection & Click Attribution Disclosure**:
  - **19.7% of bot-burst windows** (165 / 836) and **100% of slow-drip and adversarial windows** were counted as real clicks.
  - Empirical mean run-length measured from generator evaluation runs is **$L = 3.14$ consecutive windows** (replacing the previously assumed 5.6), yielding **289.0 alert episodes/hour** (replacing the previous 162.0 episodes/hour figure) `[MEASURED: eval/ANOMALY_DETECTION_REPORT.md]`.
- Full details in [`bench/results/BENCHMARK_REPORT.md`](./bench/results/BENCHMARK_REPORT.md).

---

## Production Real Architecture vs Simplified/Mock Implementation

| Component / Path | Production Real Architecture (`app-1..3`) | Simplified / Mock Test-Harness Implementation | Design Tradeoffs & Operational Boundaries |
| :--- | :--- | :--- | :--- |
| **Ingress & Routing** | 3-node containerized Spring cluster behind Nginx proxy with passive health checks (`max_fails=2 fail_timeout=5s`, `proxy_connect_timeout=500ms`) | Standalone Node.js mock (`bench_server.mjs`) on port 8089 returning synthetic 302s (retired) | Mock had zero framework overhead; real stack runs Spring Security filter chain, Lettuce Redis I/O, and Tomcat NIO threads. |
| **Rate Limiting & Abuse Prevention** | `RateLimitingService`: Token bucket rate limiter applied strictly to `POST /api/shorten` (60 req/min). The redirect endpoint `GET /{shortCode}` has **no per-IP rate limit** to preserve throughput. | N/A | Preserves high-throughput non-blocking redirect lookups without thread synchronization or lock contention on client IP keys; abuse is flagged asynchronously downstream by `ClickAnomalyService`. |
| **Click Buffer (Publisher Channel)** | `RedisStreamClickChannel`: In-memory `ArrayBlockingQueue(10,000)` buffer in front of 4-worker `ThreadPoolExecutor` calling Redis `XADD` with `MAXLEN ~ 50,000` capping. | `InMemoryClickEventChannel`: Direct in-memory `LinkedBlockingQueue` drained synchronously. | **Size**: 10,000 events (`app.queue.publisher-buffer-capacity`).<br>**Overflow Policy**: Non-blocking drop. Caller thread never stalls; `droppedCount` incremented.<br>**Drop Metric**: Exposed via `getDroppedCount()`.<br>**Crash Loss Window**: In-flight heap buffer events (max 10,000) lost on ungraceful JVM kill; flush latency <2ms under normal operation `[DERIVED: thread pool offer ~5us + Redis XADD RTT 0.25-0.5ms < 2ms drain time; under 200 RPS saturation, queue backlog elevates drain latency]`. |
| **Redirect Execution Path** | Pure non-blocking O(1) path. No `@Async` annotations or `ThreadPoolExecutor.AbortPolicy` reachable. | N/A | Guarantees zero thread starvation or rejection exceptions propagating to redirect HTTP caller. |

### Redirect Path Call Graph & Executor Reachability

```
RedirectController.redirect(shortCode, request)
  │
  ├─► urlShorteningService.getUrlByShortCode(shortCode)
  │     └─► [Spring Cache @Cacheable: "urls"]
  │           ├─► Cache Hit: Lettuce Redis GET (< 3ms)
  │           └─► Cache Fallback: UrlRepository.findByShortCode(shortCode) (Postgres)
  │
  ├─► clickService.getClientIp(request) [In-memory trusted proxy parsing]
  ├─► snowflakeIdGenerator.nextId()      [In-memory synchronized 64-bit generator]
  ├─► ClickEvent instantiation           [Immutable record on heap]
  │
  ├─► clickEventChannel.publish(event)
  │     └─► RedisStreamClickChannel.publish(event)
  │           └─► asyncPublisher.execute(() -> doPublish(event))
  │                 ├── Queue: ArrayBlockingQueue(10000) [Bounded ring buffer]
  │                 └── RejectedExecutionHandler: (r, exec) -> { droppedCount.incrementAndGet(); }
  │                     [NO AbortPolicy, NO @Async, NO caller-blocks]
  │
  └─► return ResponseEntity.status(302).header("Location", destination).build()
```

*Verification*: No `@Async` methods and no executors configured with `AbortPolicy` exist on or are reachable from the redirect execution path. Task rejection in `asyncPublisher` executes a custom drop handler that increments `droppedCount` without throwing exceptions or blocking the caller.

---

## Continuous Integration & Verification Gate

The repository enforces a cryptographic CI verification workflow (`.github/workflows/verify-benchmarks.yml`):
- **What the CI Gate Guarantees**:
  - Cryptographically locks raw k6 and multi-seed evaluation artifacts via SHA-256 manifest ([`bench/results/hash_manifest.json`](./bench/results/hash_manifest.json)).
  - Runs `node bench/run_and_generate_all_benchmarks.mjs --verify-only` to ensure all markdown report tables strictly match raw JSON point streams with **zero manual editing or fabrication**.
  - Asserts target URL and HTTP status code fidelity (asserting 302 redirects with <1% non-302 error rates).
  - Executes the full backend test suite (`mvn test`), verifying all unit and integration tests.
- **What the CI Gate Does NOT Guarantee**:
  - **Authenticity of Target Stack Identity**: The CI gate checks table-vs-raw consistency and target/status assertions, **not that the target is the genuine production application instead of a test harness mock**. Attestation of genuine application identity requires out-of-band audit and raw file provenance verification.
  - The CI gate cannot cryptographically attest the hardware execution environment or verify hardware clock isolation without trusted platform module (TPM) remote attestation.

---

## License

MIT License - See LICENSE file for details.

