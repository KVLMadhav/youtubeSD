# YouTube System Design — Learning Guide and Working Project

**Unique feature:** Resumable Upload Sessions (chunked, checksummed, retry-safe uploads that publish exactly one video)
**Working project:** Java 21 (JDK HTTP server + JDBC), PostgreSQL 16, Docker Compose. No framework, no Redis, no Kafka, no cloud.

> **How to read this guide.** Parts 1–11 are the system design. They come first and get the most depth. Part 12 is the code, Part 13 is how to run it, Part 14 connects the design to the code, and Part 15 is interview practice.
> Anything that is **not** in the working code is labelled **future design option**. If a sentence does not say that, the thing it describes really exists in the project and you can run it.

---

## Part 1 — Understand the title and set the scope

### What the system does

YouTube lets people **upload videos** and lets other people **watch them**. Everything else (comments, likes, subscriptions, recommendations, ads) is built around those two actions.

### Who uses it

| User | What they do | What they care about |
|---|---|---|
| **Creator** (uploader) | Uploads a video, adds a title, publishes | The upload must not be lost, must not fail halfway, and must come out exactly as recorded |
| **Viewer** | Opens a video, watches, skips ahead | The video starts fast and does not stop to buffer |
| **The platform** | Stores, processes and serves the video | Storage and bandwidth cost, correctness, abuse |

### The main problem it solves

Video files are **huge** (hundreds of megabytes to many gigabytes) and they travel over **unreliable networks** (mobile data, café Wi-Fi, trains). On the other side, a single video can be watched millions of times. So YouTube has two hard problems:

1. **Ingest:** get a big file from a creator to the servers safely, even if the connection drops many times.
2. **Delivery:** send that file to many viewers quickly and cheaply.

### A realistic example from beginning to end

Asha runs the channel `cooking_with_asha`. She records a 12-minute recipe video on her phone. The file is 600 MB.

1. She taps **Upload** and types the title "Masala dosa at home".
2. The app tells the server: "I am about to send a 600 MB `video/mp4` file whose SHA-256 fingerprint is `5795…7e2f`." The server creates an **upload session** and replies: "Send it in pieces of 8 MiB. That is 72 pieces. Here is your upload id."
3. The app sends piece 0, piece 1, piece 2… Each piece carries its own fingerprint, so the server can tell if any byte was damaged on the way.
4. At piece 41 her bus enters a tunnel. The connection drops. The app does **not** start again from zero. When the signal returns it asks: "Which pieces do you still need?" The server answers: "41 to 71." The app sends only those.
5. Piece 50 was actually received, but the "OK" reply was lost, so the app sends piece 50 twice. The server sees the same bytes again and simply answers "already received". Nothing is duplicated.
6. When all 72 pieces are in, the app calls **complete**. The server checks that all pieces are present, re-computes the fingerprint of the whole file, sees it matches what the app promised in step 2, and publishes **one** video.
7. Ravi opens the video. His player asks for "bytes 0 to 1 MiB", starts playing, and asks for the next part while he watches. When he jumps to minute 9, the player asks for the bytes around minute 9 directly.

### The most important operations

1. Start an upload (declare size, type and fingerprint).
2. Upload a piece (a chunk) and verify it.
3. Ask for upload progress, meaning which chunks are missing.
4. Complete the upload and publish exactly one video.
5. Read a video's metadata.
6. Stream a video, either all of it or a byte range.

Not built (future design options): transcoding into several qualities, thumbnails, search, comments, likes, subscriptions, recommendations, view counting, ads, moderation.

### What makes this interesting for a backend engineer

- **Data size:** bytes dominate everything. Metadata is tiny next to the video bytes. That one fact decides where things are stored.
- **Unreliable clients:** every request can fail halfway, be retried, arrive twice or arrive out of order. The server must stay correct anyway.
- **Concurrency:** many chunk uploads for one session can arrive in parallel, and "complete" can be called twice at the same moment (a double tap, or a retry after a timeout).
- **Read/write imbalance:** one upload, many thousands of reads. Delivery is a bandwidth problem, not a database problem.
- **Asynchronous processing:** at real scale, uploaded files go through a processing pipeline (transcoding) before they can be watched.

### Scope A — The interview-scale system design

What you would draw in an interview: mobile and web clients; an API gateway; an **upload service** with resumable sessions; **object storage** (a blob store) for raw uploads and processed files; a **metadata database**; a **message queue** and a **transcoding worker fleet** that turns the original into many resolutions and into short segments for adaptive streaming; a **CDN** that serves those segments close to viewers; plus search, recommendations, comments and view counts. We discuss growth, bottlenecks and trade-offs for all of it. Everything here that is not in the project is labelled **future design option**.

### Scope B — The working learning project

What really runs, and nothing more:

- **One Java application** (JDK `HttpServer` + JDBC + Jackson for JSON) with **7 endpoints**: health, create upload session, upload chunk, upload progress, complete upload, video metadata, video content (supports `Range`).
- **PostgreSQL** with **4 tables**: `channels`, `upload_sessions`, `upload_chunks`, `videos`.
- **Docker Compose** with **2 containers**: `db` and `app`.
- The published video is served **as uploaded**: no transcoding, no resolutions, no segments.

### Assumptions (stated, not invented silently)

| Assumption | Why |
|---|---|
| Identity is a plain `X-Channel` header naming a seeded channel (`cooking_with_asha`, `travel_ravi`). No passwords. | Real authentication (OAuth) is a separate topic. This shortcut is deliberate and is named again in the limitations. |
| The **server** picks the chunk size (256 KiB in the demo, configurable up to 8 MiB). Real uploaders use several MiB. | Small chunks make the demo show several chunks with a 600 KB file. |
| Maximum video size in the project: **50 MiB**. | Video bytes live in PostgreSQL (`bytea`) because the project may only use PostgreSQL. Real systems use object storage. |
| The client knows the whole file's SHA-256 **before** uploading. | Phones can hash a local file. It lets the server prove the final file is exactly what the client had. |
| An upload session expires **24 hours** after it is created. | Abandoned uploads must not hold storage forever. |
| A completed upload is immediately watchable as the original file. | Transcoding is a future design option. |

---

## Part 2 — Select one title-specific unique feature

### Candidates considered

| Candidate | Fit with YouTube | Real product value | Concept taught | Difficulty with Java + PostgreSQL only | Decision |
|---|---|---|---|---|---|
| **Resumable Upload Sessions** | The first thing every creator does; big files over weak networks | Uploads survive disconnects; no re-sending of gigabytes; no corrupted or duplicate videos | Idempotency, integrity (checksums), state machines, row locks, exactly-once publishing | Moderate: 3 tables, one primary key, two lock modes, one transaction | **Selected** |
| Trustworthy view counting (count a view once per viewer per window, after N seconds watched) | Very YouTube-specific | Fair counts for creators and ads | Deduplication, hot-row counters | Easy to build, but you already built event-id deduplication in the real-time analytics and autocomplete projects | Rejected, not implemented |
| Transcoding job pipeline (claim jobs, retry failed renditions) | Core of real YouTube processing | Videos in several qualities | Work queues, leases, retries | Overlaps your distributed job scheduler project; the actual transcoding needs FFmpeg, which is outside Java + PostgreSQL + Docker | Rejected, not implemented |

**Why the winner:** it sits on YouTube's most fragile path (huge files, flaky networks), it is a real problem every video platform solves (YouTube's public Data API offers resumable uploads too), and it teaches four things interviewers love: **idempotent retries, data integrity, concurrency control, and exactly-once outcomes**. It is also new compared with your earlier projects. Your Google Drive guide listed chunked upload only as a rejected idea.

### 1. Name in simple language

**Resumable Upload Sessions**: "upload a big video in numbered, fingerprinted pieces; if anything breaks, ask what is missing and send only that; publish exactly one video at the end."

### 2. The exact problem it solves

A single `POST /videos` with a 600 MB body has three failure modes:

1. **Connection drops at 90%.** Everything is lost; the creator starts again from 0%. On mobile this can happen again and again.
2. **The response is lost after the server saved the video.** The app does not know it worked, retries, and the channel now has **two copies** of the same video.
3. **Bytes are damaged in transit** (rare, but real over long transfers and buggy proxies). A corrupted video is published and nobody notices until viewers complain.

### 3. Before and after

**Before:** Asha uploads 540 MB of 600 MB, loses signal, and the app shows "Upload failed. Try again." She retries on mobile data, uses another 600 MB, and the retry happens to complete twice because she tapped the button again: two identical videos appear on her channel.

**After:** the app resumes at chunk 41 with one `GET /uploads/{id}` call, re-sends only the missing 30%, the duplicate chunk send is answered "ALREADY_RECEIVED", and the double tap on "Publish" returns the **same** video id both times.

### 4. Functional requirements and expected behaviour

| # | Requirement | Expected behaviour |
|---|---|---|
| F1 | Start a session | Client sends title, content type, total bytes, whole-file SHA-256. Server returns upload id, chunk size, total chunks, expiry. |
| F2 | Verify each chunk | Each chunk is sent with `X-Chunk-Sha256`. If the bytes do not match, it is refused with `400 CHUNK_CHECKSUM_MISMATCH` and nothing is stored. |
| F3 | Enforce the plan | Index must be `0..totalChunks-1`. Every chunk must be exactly `chunkSize` bytes, except the last, which must be the exact remainder. |
| F4 | Retry-safe chunks | The same index with the same bytes again: `200 ALREADY_RECEIVED`, stored once. The same index with **different** bytes: `409 CHUNK_CONFLICT`; the stored chunk is not replaced. |
| F5 | Resume | `GET /uploads/{id}` lists missing chunks as compact ranges such as `["2-3","5-6"]`. |
| F6 | Complete once | Complete checks all chunks are present (otherwise `409 CHUNKS_MISSING` with the list), re-hashes the whole file in order, and publishes one video. Repeating complete returns the same video with `alreadyCompleted: true`. |
| F7 | Detect a wrong file | If the assembled file's hash differs from the declared one: `422 FILE_CHECKSUM_MISMATCH`, the session becomes `FAILED`, and nothing is published. |
| F8 | Expire | After `expiresAt`, chunks and complete are refused with `410 UPLOAD_EXPIRED`; progress shows `EXPIRED`. |
| F9 | Ownership | Only the owning channel can see or change a session. Others get `404`, as if it did not exist. |

### 5. Important edge cases

- Chunks arrive **out of order** (2, then 0, then 1). This is allowed.
- The **last chunk is short** (75,712 bytes in the demo). Its size is checked exactly.
- The file size is an **exact multiple** of the chunk size. There is no tiny empty last chunk.
- A **1-byte file** is one chunk.
- **Two identical chunk retries arrive at the same moment.** One row is stored.
- **Two completes arrive at the same moment.** One video is created.
- A **chunk arrives while complete is running.** It waits, then gets `409 UPLOAD_ALREADY_COMPLETED`.
- Complete is called **before** all chunks are in. The client gets the exact missing list.
- **Every chunk is valid but the file is wrong** (chunks from another file, or a wrong declared hash). This is caught at complete.
- The session **expired** while the app was offline for two days.

### 6. Data it needs to store

- **Session:** owner, title, content type, total bytes, chunk size **at the time of creation**, total chunks, declared file hash, status (`UPLOADING`/`COMPLETED`/`FAILED`), failure reason, created/expires/completed times.
- **Chunk:** upload id, index, size, SHA-256, the bytes, received time. The key is `(upload_id, chunk_index)`.
- **Video:** id, owner, `upload_id` (**unique**), title, type, size, chunk size, hash, publish time.

### 7. API operations it needs

`POST /uploads`, `PUT /uploads/{id}/chunks/{index}`, `GET /uploads/{id}`, `POST /uploads/{id}/complete`. Plus the watch side: `GET /videos/{id}`, `GET /videos/{id}/content`.

### 8. How a request moves through the code (chunk upload)

`Api.route` matches the path, reads at most 8 MiB of body → `UploadService.putChunk` hashes the body and compares it with the header (no database yet) → opens a transaction → `UploadRepository.lockSessionShared` (`SELECT … FOR SHARE`) → checks owner, status, expiry, index, size → `insertChunkIfAbsent` (`INSERT … ON CONFLICT DO NOTHING`) → if nothing was inserted, `findChunkSha` decides between retry and conflict → commit → `Api` sends `201` or `200`.

### 9. What could fail or produce wrong results

| Failure | Wrong result if not handled |
|---|---|
| Damaged bytes | A corrupted video is published |
| Lost response, client retries | Duplicate chunk rows, or the retry is rejected and the client gives up |
| Client bug: different bytes for the same index | A good chunk is silently overwritten |
| Double "complete" | Two videos from one upload |
| Chunk written during complete | The file is verified, and then a chunk changes after verification |
| Chunks from the wrong file | Every chunk passes its own check, but the video is garbage |
| Abandoned sessions | Storage fills with half-uploaded files |
| Database down | Requests hang, threads pile up |

### 10. How the design handles them

| Failure | Mechanism |
|---|---|
| Damaged bytes | Per-chunk SHA-256 is checked **before** the database is touched |
| Lost response | Primary key `(upload_id, chunk_index)` + `ON CONFLICT DO NOTHING` + comparison with the stored hash |
| Different bytes, same index | `409 CHUNK_CONFLICT`; the stored row is never updated |
| Double complete | `SELECT … FOR UPDATE` on the session row + status check, and `videos.upload_id UNIQUE` as a backstop |
| Chunk during complete | Chunk writes hold `FOR SHARE`; complete needs `FOR UPDATE`; they cannot overlap |
| Wrong file | Whole-file SHA-256 recomputed in index order at complete; mismatch marks `FAILED` **and commits** |
| Abandoned sessions | `expires_at`, checked lazily with PostgreSQL's clock. Deleting expired chunks is a **future design option** |
| Database down | 3-second connect timeout → `503 DATABASE_UNAVAILABLE` |

### 11. Trade-offs and limitations

- Chunk bytes in PostgreSQL work for a demo but would be wrong at scale (database size, backups, write-ahead-log volume). Object storage is the real answer (future design option).
- The whole-file hash is computed **inside** the complete transaction while holding the row lock. That is fine for 50 MiB and slow for 5 GB (see Part 9).
- Expired sessions are refused but their chunks are not deleted yet.
- Creating a session is **not** idempotent. A retried `POST /uploads` makes a second empty session, which simply expires. That is a conscious choice (Part 6).
- The client must hash the whole file before starting, which means reading it twice on the device.

### 12. Engineering skill you learn

Designing an operation that is **safe to repeat**, telling a **retry** apart from a **conflict**, choosing the **right lock mode** (shared vs exclusive), proving integrity with **checksums at two levels**, and making a failure **durable** (committed) before reporting it.

### 13. How to describe it honestly

**Resume line:** "Built a Java 21 / PostgreSQL learning project modelled on YouTube's upload path: resumable chunked uploads with per-chunk and whole-file SHA-256 verification, retry-safe chunk writes using primary-key idempotency, resume-from-gap progress, and race-safe exactly-once publishing with row-level locks, covered by concurrency integration tests."

**In the interview, add:** "It is a learning project. Bytes are stored in PostgreSQL to keep the stack to Java, Postgres and Docker; in production they would go to object storage. I did not load-test it, so I don't quote throughput numbers."

### Feature traceability checklist (planned)

| Requirement | Architecture | API | Database | Java files | Runnable demonstration | Interview questions |
|---|---|---|---|---|---|---|
| F1 Start session | Upload service owns sessions | `POST /uploads` | `upload_sessions` | `Api`, `UploadService.create`, `UploadRepository.insertSession`, `ChunkPlan` | Part 13 step 5 | Q30, Q31 |
| F2 Verify chunk | Integrity check before DB | `PUT …/chunks/{i}` + `X-Chunk-Sha256` | `upload_chunks.sha256` | `UploadService.putChunk` | Part 13 step 9 | Q33 |
| F3 Enforce plan | `ChunkPlan` rules | 400 errors | `CHECK`s on sessions | `ChunkPlan`, `UploadService.putChunk` | Part 13 step 10 | Q31 |
| F4 Retry-safe chunks | PK idempotency | 201 / 200 / 409 | PK `(upload_id, chunk_index)` | `UploadRepository.insertChunkIfAbsent`, `findChunkSha` | Part 13 steps 7–8 | Q34, Q35 |
| F5 Resume | Progress read | `GET /uploads/{id}` | PK index scan | `UploadService.progress`, `ChunkPlan.missingRanges` | Part 13 step 6 | Q32 |
| F6 Complete once | Exclusive lock + unique | `POST …/complete` | `FOR UPDATE`, `videos.upload_id UNIQUE` | `UploadService.complete`, `lockSessionExclusive` | Part 13 steps 11, 14 | Q36, Q37 |
| F7 Wrong file | Whole-file re-hash | 422 then 409 | `status = FAILED`, `failure_reason` | `UploadService.complete` | Part 13 step 16 | Q38 |
| F8 Expire | Lazy expiry with DB clock | 410 | `expires_at` | `requireAcceptingChunks`, `displayState` | Part 13 step 15 | Q39 |
| F9 Ownership | 404 for other channels | 404 | `channel_id` FK | `UploadService.owned` | Part 13 step 12 | Q40 |

---

## Part 3 — Requirements and design goals

### Functional requirements (priority order)

1. **Upload a video reliably** through a **Resumable Upload Session** (F1–F9 above). *This is the unique feature and the top priority.*
2. **Publish exactly one video per completed upload**, owned by the uploading channel.
3. **Watch a video**: return metadata and stream bytes, supporting `Range` so players can start fast and seek.
4. **Report health**, including whether the database is reachable.
5. Return **clear, machine-readable errors** (`{"error": "CODE", "message": "…"}`) for every refusal.

### Non-functional requirements that actually matter here

| Requirement | Why it matters for YouTube | How we recognise success |
|---|---|---|
| **Integrity** | A published video must be byte-for-byte what the creator recorded | Per-chunk and whole-file SHA-256 checks; Part 13 compares downloaded bytes with `cmp` |
| **Idempotency / retry safety** | Mobile clients retry constantly | Repeating any chunk or complete call never creates duplicates (tests `identicalRetry…`, `manySimultaneousCompletes…`) |
| **Correctness under concurrency** | Parallel chunk uploads, double taps | Race tests pass repeatedly; the database holds exactly one video per upload |
| **Recoverability** | Disconnects are normal, not exceptional | Progress shows exactly the missing chunks; a client can resume after a restart of the app or the server, because all state is in PostgreSQL |
| **Durability** | Lost uploads destroy trust | A `201` is only sent after commit |
| **Bounded resource use** | Huge bodies must not exhaust memory | Chunk bodies capped at 8 MiB; 16 worker threads; streaming reads |
| **Fast failure** | A stuck database must not freeze the API | 3 s connect timeout → `503` (observed in about 2 ms locally when PostgreSQL was stopped) |
| **Playback start time** *(interview scale)* | Viewers leave if a video takes seconds to start | Range requests in the project; CDN + adaptive bitrate are future design options |
| **Security** | Nobody should write to someone else's upload | Ownership check → `404`. Real authentication is a future design option |
| **Maintainability** | You must be able to explain every line | Layers: `Api` → services → repositories; rules in one place (`UploadService`) |

Deliberately **not** listed: "high availability with 99.999% uptime", "global consistency" and so on. Those are real for YouTube at scale, but nothing in this project would let us observe them, so they belong to Part 11.

### The most important design challenge

- **For the title:** bytes. Video is so much bigger than everything else that storage, bandwidth and processing cost shape the whole architecture. Most of the design is about **keeping bytes out of the expensive paths** (the database and the app servers) and **close to viewers** (CDN).
- **For the feature:** making a long, multi-request operation behave like **one correct operation** even though its pieces can fail, repeat, race and arrive out of order. The decisive moment is **complete**: it must see a frozen, fully verified set of chunks and must happen once.

---

## Part 4 — Capacity estimation

> These are **learning assumptions**, not real YouTube measurements. Round numbers make the arithmetic easy to do on a whiteboard.

### Assumptions

| Quantity | Assumed value |
|---|---|
| Daily active viewers | 100 million |
| Videos watched per viewer per day | 5 |
| Average watch time per play | 8 minutes |
| Average streaming bitrate | 2 Mbit/s |
| New uploads per day | 1 million |
| Average original upload size | 300 MB |
| Chunk size (production) | 8 MiB |
| Peak / average ratio | 3× |

### Calculations

**Uploads per second**
1,000,000 / 86,400 s ≈ **11.6 uploads started per second** on average, about **35/s at peak**.
*Meaning:* creating sessions is a light load. A single database could handle this part.

**Chunk requests per second**
300 MB / 8 MiB ≈ 36 chunks per upload → 36 million chunk requests/day → 36,000,000 / 86,400 ≈ **417/s average**, about **1,250/s at peak** (plus retries).
*Meaning:* each chunk request also moves 8 MiB of data. The request count is fine. The **bytes** are the load.

**Upload bandwidth (ingress)**
1,000,000 × 300 MB = 300 TB/day → 300 TB / 86,400 s ≈ **3.5 GB/s ≈ 28 Gbit/s average**, about **85 Gbit/s at peak**.
*Meaning:* no single machine accepts this. Upload servers must be many, stateless, and spread across regions. The bytes must stream straight into storage.

**Storage growth**
Originals: 300 TB/day. Assume processed versions (several qualities) add about the same again: ~600 TB/day → **~220 PB/year**, and with 3 replicas ~**660 PB/year** of raw disk.
*Meaning:* bytes must live in **object storage** (cheap, replicated, practically unlimited), never in a relational database. Old, rarely watched videos can move to colder, cheaper storage.

**Metadata growth**
About 1 KB per video row: 1 GB/day, ~365 GB/year. Chunk tracking rows (without bytes) at ~200 bytes × 36 M/day ≈ 7 GB/day, deleted after completion.
*Meaning:* metadata fits comfortably in a relational database for years (with some partitioning eventually). The database is **not** the bottleneck if it only holds metadata.

**Plays and egress bandwidth**
Plays: 100 M × 5 = 500 M/day ≈ **5,800 plays/s** average, ~17,000/s at peak.
Watch minutes: 500 M × 8 = 4 billion minutes/day. Average concurrent viewers = 4×10⁹ / 1,440 minutes per day ≈ **2.8 million** watching at any moment.
Egress: 2.8 M × 2 Mbit/s ≈ **5.6 Tbit/s average**, ~17 Tbit/s at peak.
*Meaning:* egress is **about 200 times ingress**. No origin can serve this. A **CDN** with edge caches is not an optimisation here; it is required.

**Read:write ratio for bytes**
Uploaded per day: 300 TB. Streamed per day: 5.6 Tbit/s × 86,400 s / 8 ≈ 60 PB. Ratio ≈ **200 : 1**.

### How the estimates drive design decisions

| Estimate | Decision it forces |
|---|---|
| 28–85 Gbit/s ingress | Stateless upload servers; chunked uploads so each request is short and retryable; bytes streamed directly to object storage |
| ~220 PB/year | Object storage, not PostgreSQL `bytea`; lifecycle rules for cold storage |
| 1 GB/day metadata | A relational database is fine for metadata and session state |
| 5.6 Tbit/s egress, 200:1 | CDN with edge caching; segments, not whole files |
| 1,250 chunk requests/s at peak | The per-chunk database work must be tiny: one indexed insert, no full-file work |

### The learning project's own numbers

Maximum 50 MiB per video, 256 KiB chunks → at most 200 chunk rows per upload. Each chunk request holds at most one chunk (≤ 8 MiB by configuration) in memory; with 16 worker threads the worst case is 128 MiB of request bodies. No benchmark was run, so no throughput figure is claimed.

---

## Part 5 — High-level system design

### 5.1 Architecture of the actual working project

```mermaid
flowchart LR
    C["Client<br/>(curl / phone app)"] -->|HTTP JSON + raw chunk bytes| API

    subgraph APP["app container — Java 21"]
        API["Api<br/>routing, body limits,<br/>JSON, Range headers"]
        US["UploadService<br/>UNIQUE FEATURE RULES<br/>checksums · plan · retry vs conflict<br/>· complete-once"]
        VS["VideoService<br/>metadata · byte-range playback"]
        CP["ChunkPlan / ByteRange<br/>pure arithmetic"]
        UR["UploadRepository<br/>SQL: sessions, chunks, locks"]
        VR["VideoRepository<br/>SQL: videos"]
        DB["Db<br/>connections + transactions"]
        API --> US
        API --> VS
        US --> CP
        VS --> CP
        US --> UR
        US --> VR
        VS --> UR
        VS --> VR
        UR --> DB
        VR --> DB
    end

    DB -->|JDBC| PG[("db container — PostgreSQL 16<br/>channels · upload_sessions<br/>upload_chunks · videos")]
```

**Component jobs**

| Component | Job | Owns which rules |
|---|---|---|
| `Api` | Turns HTTP into method calls and results into HTTP | Well-formed input only: path, method, JSON shape, body ≤ 8 MiB (chunks) / 16 KiB (JSON), status codes |
| `UploadService` | **The unique feature** | Validation, checksums, chunk plan, retry vs conflict, expiry, ownership, complete-once, failure recording |
| `VideoService` | The watch side | "Video exists", "every chunk needed is present", streaming the right slice |
| `ChunkPlan`, `ByteRange` | Pure calculations | Chunk count and sizes, offset → chunk, missing ranges, Range parsing |
| `UploadRepository`, `VideoRepository` | SQL only | None (they answer and write; they do not decide) |
| `Db` | Connections and transaction boundaries | Timeouts; commit/rollback |
| PostgreSQL | Durable state | **Last-line rules:** keys, unique constraints, `CHECK`s, foreign keys, row locks |

**Why this structure.** Each rule has exactly one home, so you can point at a file when the interviewer asks "where is that enforced?". The database enforces the rules that must hold **even if the Java code has a bug** (one chunk per index, one video per upload, sizes consistent). The service enforces rules that need context (who is asking, is it expired, what did you send before).

### 5.2 Walking through two requests

**A normal request: watch part of a video.** The player sends `GET /videos/3caf…/content` with `Range: bytes=262100-262199`. `Api` passes the id and header to `VideoService.prepare`. That loads the video row, `ByteRange.decide` turns the header into bytes 262100–262199, and `ChunkPlan.chunkOf` says those bytes live in chunks 0 and 1. A count query confirms both chunks exist. `Api` sends `206 Partial Content` with `Content-Range: bytes 262100-262199/600000`, and `VideoService.stream` reads only chunks 0 and 1 and writes the 44 + 56 bytes that fall inside the range.

**A unique-feature request: retry a chunk whose response was lost.** The app sends `PUT /uploads/5632…/chunks/1` again with the same bytes and header. `UploadService.putChunk` re-hashes the body (it matches the header), locks the session row in shared mode, checks owner/status/expiry/index/size, and runs `INSERT … ON CONFLICT DO NOTHING`. Zero rows are inserted, so it reads the stored hash. It is equal, so the result is `ALREADY_RECEIVED`, HTTP `200`. The database is unchanged.

### 5.3 Future design (interview scale) — **not in the project**

```mermaid
flowchart LR
    Creator --> GW[API gateway<br/>auth, rate limits]
    Viewer --> CDN[CDN edge caches]
    GW --> UPL[Upload service<br/>stateless, many instances]
    UPL -->|session + chunk metadata| MDB[(Metadata DB<br/>sharded by video/channel)]
    UPL -->|chunk bytes| RAW[(Object storage<br/>raw uploads)]
    UPL -->|upload completed event| Q[[Message queue]]
    Q --> TX[Transcoding workers<br/>several resolutions,<br/>short segments]
    TX --> PROC[(Object storage<br/>processed segments)]
    TX -->|status READY| MDB
    CDN -->|cache miss| PROC
    GW --> META[Video metadata service]
    META --> MCACHE[(Metadata cache)]
    MCACHE --> MDB
    GW --> OTHER[Search · comments ·<br/>views · recommendations]
```

Every box except "Upload service" and "Metadata DB" is a **future design option**, and even those two are only small versions in the project (one app, one database, bytes in the database).

---

## Part 6 — API design

Common rules:
- Upload endpoints require `X-Channel: <handle>`. Missing → `401 CHANNEL_REQUIRED`; unknown → `401 UNKNOWN_CHANNEL`.
- Errors always look like `{"error": "CODE", "message": "…", …extra fields}`.
- Unknown path → `404 NOT_FOUND`; wrong method → `405 METHOD_NOT_ALLOWED`; malformed id → `400 INVALID_ID`.
- If PostgreSQL is unreachable → `503 DATABASE_UNAVAILABLE`. Any other unexpected error → `500 INTERNAL_ERROR` (details go to the server log, not to the client).

### 6.1 `GET /health`

- **Purpose:** is the app up, and can it reach the database?
- **200:** `{"status":"UP","database":"UP"}`
- **503:** `{"status":"DEGRADED","database":"DOWN"}`
- **Repeatable:** yes, read-only.

### 6.2 `POST /uploads` — start a Resumable Upload Session

- **Request body:**
```json
{"title":"Masala dosa at home","contentType":"video/mp4","totalBytes":600000,
 "fileSha256":"5795000cb0918563eaadce139dfaf097992b3ee2b68bd08ba4d4aee5bff47e2f"}
```
- **201 Created** (+ `Location: /uploads/{id}`):
```json
{"uploadId":"5632725e-1bad-4092-bf5a-f9920ed28ad6","status":"UPLOADING","totalBytes":600000,
 "chunkSize":262144,"totalChunks":3,"expiresAt":"2026-12-21T04:40:51.312728Z",
 "chunkUrlTemplate":"/uploads/5632725e-1bad-4092-bf5a-f9920ed28ad6/chunks/{index}"}
```
- **Errors:** `400 VALIDATION_FAILED` (all problems listed together), `400 INVALID_JSON` (bad JSON or unknown fields), `413 BODY_TOO_LARGE` (> 16 KiB), `401`.
- **Rules:** title 1–100 characters after trimming; `contentType` like `video/mp4`; `1 ≤ totalBytes ≤ MAX_VIDEO_BYTES`; `fileSha256` is 64 hex characters (case-insensitive, stored lowercase). The **server** chooses the chunk size.
- **Calling it twice:** creates **two** sessions. That is acceptable: an unused session holds no bytes and expires in 24 hours. Making it idempotent would need an `Idempotency-Key` table. That is worth doing when creating is expensive, which it is not here (Part 10, comparison 8).

### 6.3 `PUT /uploads/{uploadId}/chunks/{index}` — upload one chunk

- **Headers:** `X-Channel`, `X-Chunk-Sha256: <64 hex>`. **Body:** the raw bytes (`--data-binary`).
- **201 Created** (first time):
```json
{"uploadId":"5632…","chunkIndex":0,"result":"STORED","receivedChunks":1,"totalChunks":3}
```
- **200 OK** (identical retry): same shape with `"result":"ALREADY_RECEIVED"`.
- **Errors:**

| Status | Code | When |
|---|---|---|
| 400 | `CHUNK_CHECKSUM_REQUIRED` | Header missing or not 64 hex characters |
| 400 | `CHUNK_CHECKSUM_MISMATCH` | Bytes do not match the header (includes `receivedSha256`) |
| 400 | `INVALID_CHUNK_INDEX` | Index is not a number |
| 400 | `CHUNK_INDEX_OUT_OF_RANGE` | Index < 0 or ≥ `totalChunks` |
| 400 | `CHUNK_SIZE_MISMATCH` | Wrong length for that index |
| 404 | `UPLOAD_NOT_FOUND` | No such session **for this channel** |
| 409 | `CHUNK_CONFLICT` | Index already stored with different bytes (includes `storedSha256`) |
| 409 | `UPLOAD_ALREADY_COMPLETED` / `UPLOAD_FAILED` | Session is no longer accepting chunks |
| 410 | `UPLOAD_EXPIRED` | Past `expiresAt` |
| 413 | `CHUNK_TOO_LARGE` | Body > 8 MiB |

- **Why PUT, not POST:** `PUT` to a specific address means "this resource is exactly this", and repeating it has the same effect. That is precisely the meaning of chunk *i*. The URL contains the index, so the client, not the server, decides where the bytes go.
- **Calling it twice:** same effect (`ALREADY_RECEIVED`). This is the property that makes blind retries safe.

### 6.4 `GET /uploads/{uploadId}` — progress, used to resume

- **200:**
```json
{"uploadId":"5632…","state":"UPLOADING","totalBytes":600000,"chunkSize":262144,"totalChunks":3,
 "receivedChunks":2,"receivedBytes":337856,"missingChunks":["1"],"expiresAt":"2026-12-21T04:40:51.312728Z"}
```
- `state` ∈ `UPLOADING`, `EXPIRED`, `COMPLETED` (then `videoId` is included), `FAILED` (then `failureReason` is included).
- **Errors:** `404 UPLOAD_NOT_FOUND`, `401`.
- **Repeatable:** yes, read-only.

### 6.5 `POST /uploads/{uploadId}/complete` — verify and publish

- **201 Created** (this call published):
```json
{"videoId":"3caf35f3-…","uploadId":"5632…","alreadyCompleted":false,
 "video":{"id":"3caf35f3-…","channel":"cooking_with_asha","title":"Masala dosa at home",
          "contentType":"video/mp4","sizeBytes":600000,"sha256":"5795…7e2f",
          "publishedAt":"2026-12-20T04:40:51.616440Z","contentUrl":"/videos/3caf35f3-…/content"}}
```
- **200 OK** (a repeat): the same body with `"alreadyCompleted": true` and the **same** `videoId`.
- **Errors:** `409 CHUNKS_MISSING` (with `missingChunks`), `422 FILE_CHECKSUM_MISMATCH` (then the session is `FAILED`), `409 UPLOAD_FAILED` (a repeat after failure), `410 UPLOAD_EXPIRED`, `404`, `401`.
- **Why POST:** it is an action, not a resource write. We make it idempotent ourselves, through the status check and the unique key.
- **Calling it twice:** same effect; one video. This matters because "Publish" is exactly the button people double-tap, and exactly the request whose response gets lost.

### 6.6 `GET /videos/{videoId}` — metadata

- **200:** the `video` object shown above. **404 `VIDEO_NOT_FOUND`.** No `X-Channel` needed: published videos are public in this project.

### 6.7 `GET /videos/{videoId}/content` — playback

- **No `Range`:** `200`, full file, `Content-Length: 600000`, `Accept-Ranges: bytes`.
- **`Range: bytes=262100-262199`:** `206 Partial Content`, `Content-Range: bytes 262100-262199/600000`, 100 bytes.
- **Supported:** `bytes=a-b`, `bytes=a-`, `bytes=-n`. Multi-range or malformed headers are ignored and you get `200` with the full file, which HTTP allows.
- **Unsatisfiable** (`bytes=600000-`): `416 RANGE_NOT_SATISFIABLE` with `Content-Range: bytes */600000`.
- **Repeatable:** yes.

### How the APIs support the scenario

Asha's story maps one-to-one onto the API: start (6.2), many chunk PUTs (6.3), the tunnel → `GET` progress (6.4) → re-send `41-71`, the lost response → repeated PUT (6.3, `200`), the double tap → repeated complete (6.5, `200`, same id). Ravi's player uses 6.6 and 6.7 with ranges.

---

## Part 7 — Database and data model

### 7.1 Tables and why each exists

| Table | Why it exists | Without it |
|---|---|---|
| `channels` | Who owns uploads and videos | No ownership rule; anyone could finish anyone's upload |
| `upload_sessions` | The promise made at the start (size, hash, chunk size) and the session's state | Chunks could not be checked against anything; nothing to expire; nothing to lock |
| `upload_chunks` | The pieces received so far, each with its checksum | No resume, no retry detection |
| `videos` | What viewers can watch, created exactly once per upload | Progress and publishing would be mixed together |

**How the unique feature changes the model.** A simple "upload a file" design needs only `videos`. The feature adds a **session** with a state machine and a **chunk table** keyed by position. It also changes how video bytes are found: a video's bytes are the chunks of its upload (`videos.upload_id → upload_chunks`), so completing an upload does not copy 600 MB a second time.

### 7.2 ER diagram

```mermaid
erDiagram
    channels ||--o{ upload_sessions : "starts"
    channels ||--o{ videos : "owns"
    upload_sessions ||--o{ upload_chunks : "holds (ON DELETE CASCADE)"
    upload_sessions ||--o| videos : "publishes at most one (upload_id UNIQUE)"

    channels {
        bigint id PK
        text handle UK
        timestamptz created_at
    }
    upload_sessions {
        uuid id PK
        bigint channel_id FK
        text title
        text content_type
        bigint total_bytes
        int chunk_size
        int total_chunks
        text file_sha256
        text status "UPLOADING | COMPLETED | FAILED"
        text failure_reason
        timestamptz created_at
        timestamptz expires_at
        timestamptz completed_at
    }
    upload_chunks {
        uuid upload_id PK,FK
        int chunk_index PK
        int size_bytes
        text sha256
        bytea data
        timestamptz received_at
    }
    videos {
        uuid id PK
        bigint channel_id FK
        uuid upload_id UK,FK
        text title
        text content_type
        bigint size_bytes
        int chunk_size
        text sha256
        timestamptz published_at
    }
```

### 7.3 Upload session state machine

```mermaid
stateDiagram-v2
    [*] --> UPLOADING : POST /uploads
    UPLOADING --> UPLOADING : PUT chunk (STORED or ALREADY_RECEIVED)
    UPLOADING --> COMPLETED : complete, all chunks present and file hash matches
    UPLOADING --> FAILED : complete, file hash mismatch
    UPLOADING --> EXPIRED_VIEW : now() >= expires_at
    note right of EXPIRED_VIEW
      Not a stored status.
      Computed at read time:
      status stays UPLOADING,
      API shows "EXPIRED" and refuses writes (410).
    end note
    COMPLETED --> COMPLETED : complete again (200, same video)
    FAILED --> FAILED : complete again (409 UPLOAD_FAILED)
```

### 7.4 Columns, types and constraints that protect correctness

**`upload_sessions`**

| Column / constraint | Type / rule | Why |
|---|---|---|
| `id` | `uuid` | Generated in Java. Unguessable, so ids cannot be enumerated |
| `total_bytes` | `bigint > 0` | Files over 2 GB need 64-bit integers |
| `chunk_size` | `int > 0`, **stored per session** | Changing the server's default later must not break sessions already in progress |
| `total_chunks` | `CHECK (total_chunks = (total_bytes + chunk_size - 1) / chunk_size)` | The database itself refuses an inconsistent plan |
| `file_sha256` | `CHECK (~ '^[0-9a-f]{64}$')` | Always lowercase hex, so string comparison is safe |
| `status` | `CHECK IN ('UPLOADING','COMPLETED','FAILED')` | No typo states |
| `CHECK ((status='COMPLETED') = (completed_at IS NOT NULL))` | | A completed session always has a time, and only completed ones do |
| `CHECK ((status='FAILED') = (failure_reason IS NOT NULL))` | | A failure is always explained |
| `expires_at` | `CHECK (expires_at > created_at)` | No session that is born expired |

**`upload_chunks`**

| Column / constraint | Why |
|---|---|
| **`PRIMARY KEY (upload_id, chunk_index)`** | **The core of the feature.** At most one stored chunk per position. It also gives the index used by "which chunks do I have?" and "read chunks 3..5". |
| `CHECK (octet_length(data) = size_bytes)` | The stored size cannot lie about the stored bytes |
| `REFERENCES upload_sessions ON DELETE CASCADE` | Deleting a session removes its chunks |

What the schema **cannot** express easily: "`chunk_index < total_chunks` of the parent session" (a `CHECK` cannot look at another table). Java enforces it; a trigger could add it as a database rule (Part 10).

**`videos`**

| Column / constraint | Why |
|---|---|
| **`upload_id UNIQUE`** | Even if the application lock were wrong, a second video for the same upload is impossible |
| `REFERENCES upload_sessions` **without** cascade | You cannot delete the session (and therefore the chunks) of a live video |
| `chunk_size` copied in | Playback needs it to map bytes to chunks without reading the session |

### 7.5 Indexes

| Index | Created by | Supports |
|---|---|---|
| `channels_handle_key` | `UNIQUE` | Resolving `X-Channel` → id on every upload request |
| `upload_sessions_pkey` | PK | Every session lookup and lock |
| `upload_chunks_pkey (upload_id, chunk_index)` | PK | Conflict detection on insert; listing received indexes in order; range reads for hashing and playback |
| `videos_pkey`, `videos_upload_id_key` | PK, UNIQUE | Video lookup; "the video for this upload" on repeat complete |

**No extra indexes were added**, because no query needs one. Two you might add later, with their reason:
- `upload_sessions (expires_at) WHERE status = 'UPLOADING'`, for a cleanup job that finds expired sessions (future design option).
- `videos (channel_id, published_at DESC)`, for a "channel's videos" page (that endpoint does not exist in the project).

You can see the PK being used (output from the real run):
```
Bitmap Index Scan on upload_chunks_pkey
  Index Cond: (upload_id = '2bdf11a5-…'::uuid)
```

### 7.6 Example rows (from the real demo run)

```
 upload   | title               | status    | total_chunks | have | expired
----------+---------------------+-----------+--------------+------+---------
 13ff0b74 | Expiry test         | UPLOADING |            3 |    0 | t
 5632725e | Masala dosa at home | COMPLETED |            3 |    3 | f
 2bdf11a5 | Race test           | COMPLETED |            3 |    3 | f
 87c44f0b | Wrong hash          | FAILED    |            3 |    3 | f

 upload   | chunk_index | size_bytes | sha_prefix
----------+-------------+------------+--------------
 5632725e |           0 |     262144 | e7f873a9f078
 5632725e |           2 |      75712 | 204961bda691   <- arrived before chunk 1
 5632725e |           1 |     262144 | 703f080ef869
```

Notice that the "Expiry test" row still says `UPLOADING` while `expired` is true. That is lazy expiry: the stored status does not change, and the API reports `EXPIRED`.

### 7.7 The important SQL, explained

**1. Lock the session for a chunk write (shared)**
```sql
SELECT …, expires_at <= now() AS expired FROM upload_sessions WHERE id = ? FOR SHARE;
```
`FOR SHARE` means "nobody may change or exclusively lock this row until I finish, but other readers that also say `FOR SHARE` are welcome". Chunk 0 and chunk 5 of the same upload can be written at the same time. `expires_at <= now()` uses the **database's** clock, so every app server agrees on expiry even if their clocks drift.

**2. Store a chunk at most once**
```sql
INSERT INTO upload_chunks (upload_id, chunk_index, size_bytes, sha256, data)
VALUES (?, ?, ?, ?, ?)
ON CONFLICT (upload_id, chunk_index) DO NOTHING;
```
It returns 1 row affected (stored) or 0 (the index already exists). Then:
```sql
SELECT sha256 FROM upload_chunks WHERE upload_id = ? AND chunk_index = ?;
```
Same hash → retry (`200`). Different hash → conflict (`409`).

*Failure scenario it prevents:* two copies of a retry race. Without the primary key, both `INSERT`s succeed and the file has a duplicated piece. With it, the second `INSERT` **waits** for the first transaction on the key, then does nothing, and the separate `SELECT` (a fresh snapshot under READ COMMITTED) sees the committed row. If the first transaction had rolled back instead, the second would have inserted. Either way, one row.

**3. Lock the session for completion (exclusive)**
```sql
SELECT … FROM upload_sessions WHERE id = ? FOR UPDATE;
```
`FOR UPDATE` waits for every `FOR SHARE` holder (in-flight chunk writes) to finish, and blocks new ones until this transaction ends. So complete sees a **frozen** set of chunks.

*Failure scenario it prevents:* two "complete" calls. Without the lock, both read `UPLOADING`, both hash, and both insert a video (the second insert would hit `UNIQUE` and fail with a confusing 500). With the lock, call B waits; when A commits, B's `SELECT … FOR UPDATE` re-reads the newest version of the row, sees `COMPLETED`, and returns A's video with `200`.

*Second scenario:* a late chunk during complete. Without the lock, complete hashes chunks 0–71, then a buggy client's write to chunk 3 commits, and the stored file no longer matches the verified hash. With the lock, the chunk write waits, then sees `COMPLETED` and gets `409`.

**4. Stream chunks in order (hashing and playback)**
```sql
SELECT chunk_index, data FROM upload_chunks
WHERE upload_id = ? AND chunk_index BETWEEN ? AND ? ORDER BY chunk_index;
```
It runs with auto-commit off and `fetchSize = 4`, so the JDBC driver pulls 4 rows at a time instead of the whole file.

**5. Record a failure and keep it**
```sql
UPDATE upload_sessions SET status = 'FAILED', failure_reason = ? WHERE id = ?;
```
The service **returns** (it does not throw) so this commits, and only then reports `422`. If it threw, the rollback would erase the failure, and the next retry would hash the whole file again and fail again, forever.

**6. Publish**
```sql
INSERT INTO videos (…) VALUES (…);
UPDATE upload_sessions SET status = 'COMPLETED', completed_at = now() WHERE id = ?;
```
Both statements run in the same transaction as the lock and the hash check: either a video exists **and** the session is `COMPLETED`, or neither.

---

## Part 8 — Low-level design and request flows

### 8.1 Layers in simple terms

- **API layer (`Api`)**: the receptionist. Checks that the request is readable (right path, right method, body not too big, valid JSON), then hands it on. It never decides business questions.
- **Service layer (`UploadService`, `VideoService`)**: the manager. Knows the rules: "is this chunk the right size?", "is this a retry or a conflict?", "may this be completed?". It **decides where transactions begin and end**.
- **Data access layer (`UploadRepository`, `VideoRepository`, `Db`)**: the filing clerk. Runs SQL and returns rows. It knows **how** to lock, not **when**.

**Where validation happens:** shape checks in `Api` (JSON parsing, numeric index, UUID format, body size); business validation in `UploadService` (title, type, size limits, hash format, plan rules); final guarantees in PostgreSQL (keys, `CHECK`s).
**Where the unique feature's rules belong:** all of them are in `UploadService`, so one file explains the feature.

### 8.2 Class diagram (matches the code exactly)

```mermaid
classDiagram
    class Main {
        +main(String[])
    }
    class Api {
        -UploadService uploads
        -VideoService videos
        -Db db
        +start(int port)
        +stop()
        -route(HttpExchange)
        -sendContent(HttpExchange, UUID)
    }
    class UploadService {
        +MAX_CHUNK_SIZE int
        +create(String channel, CreateUploadRequest) UploadCreated
        +putChunk(String channel, UUID, int index, String sha, byte[]) ChunkReceipt
        +progress(String channel, UUID) UploadProgress
        +complete(String channel, UUID) CompleteResult
        -requireChannel(Connection, String) long
        -owned(SessionRow, long, UUID) SessionRow
        -requireAcceptingChunks(SessionRow)
    }
    class VideoService {
        +get(UUID) VideoView
        +prepare(UUID, String range) Playback
        +stream(Playback, OutputStream)
        +view(VideoRow) VideoView
    }
    class UploadRepository {
        +findChannelId()
        +insertSession()
        +findSession()
        +lockSessionShared()
        +lockSessionExclusive()
        +insertChunkIfAbsent() boolean
        +findChunkSha()
        +receivedIndexes()
        +receivedBytes()
        +countChunksBetween()
        +forEachChunk()
        +markCompleted()
        +markFailed()
    }
    class VideoRepository {
        +insertFromSession()
        +findById()
        +findByUploadId()
    }
    class Db {
        +read(Work) T
        +inTransaction(Work) T
    }
    class ChunkPlan {
        <<record>>
        totalBytes long
        chunkSize int
        +totalChunks() int
        +expectedSize(int) int
        +chunkOf(long) int
        +missingRanges(int, List)$ List
    }
    class ByteRange {
        <<record>>
        start long
        end long
        +decide(String, long)$ Decision
    }
    class Failure {
        <<exception>>
        status int
        code String
        details Map
    }
    class Models {
        <<records>>
        CreateUploadRequest
        UploadCreated
        ChunkReceipt
        UploadProgress
        CompleteResult
        VideoView
        Health
        SessionRow
        VideoRow
    }
    Main --> Api
    Main --> UploadService
    Main --> VideoService
    Api --> UploadService
    Api --> VideoService
    Api --> Db
    UploadService --> UploadRepository
    UploadService --> VideoRepository
    UploadService --> Db
    UploadService --> ChunkPlan
    VideoService --> UploadRepository
    VideoService --> VideoRepository
    VideoService --> ByteRange
    VideoService --> ChunkPlan
    UploadRepository --> Models
    VideoRepository --> Models
    UploadService ..> Failure : throws
    VideoService ..> Failure : throws
```

### 8.3 Flow 1 — A normal successful request (watch a range)

1. **API receives:** `GET /videos/3caf…/content`, `Range: bytes=262100-262199`.
2. **Java:** `Api.route` → `Api.sendContent` → `VideoService.prepare`.
3. **PostgreSQL:** `SELECT … FROM videos JOIN channels …` (1 row); `SELECT count(*) FROM upload_chunks WHERE upload_id=? AND chunk_index BETWEEN 0 AND 1` → 2.
4. **Java:** `Api` sets `206`, `Content-Range`, `Content-Length: 100`; `VideoService.stream` → `UploadRepository.forEachChunk(0..1)` → `writeSlice` writes 44 bytes from chunk 0 and 56 bytes from chunk 1.
5. **Response:** `206 Partial Content` with exactly those 100 bytes.

### 8.4 Flow 2 — The unique feature: upload, lose a chunk, resume, complete

```mermaid
sequenceDiagram
    participant App as Phone app
    participant API as Api
    participant US as UploadService
    participant PG as PostgreSQL

    App->>API: POST /uploads {title, contentType, totalBytes, fileSha256}
    API->>US: create()
    US->>PG: INSERT upload_sessions (expires_at = now() + 24h)
    API-->>App: 201 {uploadId, chunkSize 262144, totalChunks 3}

    App->>API: PUT /chunks/0 (+X-Chunk-Sha256)
    API->>US: putChunk()
    Note over US: hash body = header? yes (no DB yet)
    US->>PG: BEGIN, SELECT session FOR SHARE
    US->>PG: INSERT chunk 0 ON CONFLICT DO NOTHING (1 row)
    US->>PG: COMMIT
    API-->>App: 201 STORED

    App--xAPI: PUT /chunks/1 ... connection drops
    App->>API: PUT /chunks/2
    API-->>App: 201 STORED

    App->>API: GET /uploads/{id}
    API->>US: progress()
    US->>PG: SELECT chunk_index ... ORDER BY chunk_index → [0, 2]
    API-->>App: 200 missingChunks ["1"]

    App->>API: PUT /chunks/1
    API-->>App: 201 STORED

    App->>API: POST /complete
    API->>US: complete()
    US->>PG: BEGIN, SELECT session FOR UPDATE
    US->>PG: SELECT indexes → 3 of 3
    US->>PG: stream chunks 0..2 → SHA-256 matches fileSha256
    US->>PG: INSERT videos, UPDATE session COMPLETED, COMMIT
    API-->>App: 201 {videoId, alreadyCompleted false}
```

### 8.5 Flow 3 — An invalid request (damaged chunk)

1. **API receives:** `PUT /uploads/5632…/chunks/1` with the bytes of chunk 1 but the header of chunk 0.
2. **Java:** `Api.readBody` reads 262,144 bytes (under the 8 MiB limit) → `UploadService.putChunk` → `sha256Hex(body)` ≠ header.
3. **PostgreSQL:** **nothing.** We do not even open a connection. A bad chunk costs the database nothing.
4. **Response:** `400 {"error":"CHUNK_CHECKSUM_MISMATCH", …, "chunkIndex":1, "receivedSha256":"703f…"}`. The client re-sends just this chunk.

### 8.6 Flow 4 — A race: two "complete" calls at the same time

```mermaid
sequenceDiagram
    participant A as Request A
    participant B as Request B
    participant PG as PostgreSQL

    A->>PG: BEGIN, SELECT session FOR UPDATE  (gets lock)
    B->>PG: BEGIN, SELECT session FOR UPDATE  (waits...)
    A->>PG: all chunks present, hash OK
    A->>PG: INSERT videos (id V1), UPDATE status = COMPLETED
    A->>PG: COMMIT (releases lock)
    Note over B,PG: B's SELECT now returns the newest row version: COMPLETED
    B->>PG: SELECT video by upload_id → V1
    B->>PG: COMMIT
    A-->>A: 201 {videoId V1, alreadyCompleted false}
    B-->>B: 200 {videoId V1, alreadyCompleted true}
```

Observed in the real run with five simultaneous `curl` calls: `201, 200, 200, 200, 200`, and `SELECT count(*) FROM videos WHERE upload_id = …` → `1`.

---

## Part 9 — System design deep dive

Each topic follows: **Problem → example → chosen design → why it works → trade-off → at larger scale.**

### 9.1 Where is the bottleneck?

- **Problem:** something saturates first as load grows.
- **Example:** 1,250 chunk requests/s at peak, each carrying 8 MiB.
- **Chosen design (project):** bytes go through the app into PostgreSQL. That is the bottleneck: every byte is written to the table, to the write-ahead log, and to backups.
- **Why it works here:** 50 MiB files, one user at a time on a laptop.
- **Trade-off:** simplest possible stack, terrible byte throughput.
- **At larger scale:** bytes go to object storage (future design option). Upload servers become pass-through streamers, or the client uploads **directly** to storage with a short-lived signed URL, and the database stores only chunk metadata. The next bottleneck becomes network egress for viewers, which is solved by a CDN.

### 9.2 How indexes affect the important queries

- **Problem:** "which chunks do you have?" and "give me chunks 40–41" run on every resume and every seek.
- **Example:** an upload with 256 chunks among 36 million chunk rows created per day.
- **Chosen design:** the primary key `(upload_id, chunk_index)` is itself a B-tree ordered by upload, then by index. Both queries become a short scan of one key range.
- **Why it works:** cost depends on the chunks of **this** upload, not the size of the table.
- **Trade-off:** every insert updates the index (a small cost, paid once per chunk).
- **At larger scale:** partition `upload_chunks` by creation day, so cleanup is `DROP PARTITION` instead of a huge `DELETE` (future design option).

### 9.3 What happens when requests arrive at the same time?

| Race | Mechanism | Result |
|---|---|---|
| Two different chunks, same upload | Both take `FOR SHARE` | Run in parallel |
| Same chunk twice | PK + `ON CONFLICT DO NOTHING` | One row; one `201`, the others `200` |
| Two completes | `FOR UPDATE` + status check (+ `UNIQUE`) | One video; one `201`, the others `200` |
| Chunk during complete | `FOR SHARE` vs `FOR UPDATE` | The chunk waits, then gets `409 UPLOAD_ALREADY_COMPLETED` |

- **Trade-off:** while complete hashes the file, chunk writes for **that** upload wait. Other uploads are unaffected.
- **At larger scale:** keep the same idea, but make the lock hold time short: verify asynchronously by moving the session to a `VERIFYING` status in one short transaction, then hashing outside any lock (future design option).

### 9.4 Where a transaction is needed

- **Chunk write:** lock + checks + insert + count must see one consistent session state. ✔ one transaction.
- **Complete:** lock + presence check + hash + video insert + status update must all happen or none. ✔ one transaction.
- **Progress:** read-only; auto-commit is fine. A slightly stale count is harmless.
- **Failure recording:** must **commit**, not roll back, before the error is reported.

### 9.5 What if the database is unavailable?

- **Problem:** PostgreSQL restarts or the network splits.
- **Example (observed):** PostgreSQL stopped → `GET /health` returned `503 DEGRADED/DOWN`, and `GET /uploads/{id}` returned `503 DATABASE_UNAVAILABLE` in about 2 ms. After restarting, both worked again with no app restart.
- **Chosen design:** 3 s connect timeout, 30 s socket timeout, SQLState `08…` mapped to `503`. No state lives in the app, so nothing is lost: chunks already committed are safe; an in-flight chunk is rolled back and the client re-sends it.
- **Trade-off:** uploads stop while the database is down.
- **At larger scale:** a replica with automatic failover, a connection pool with health checks, and client back-off with jitter (future design options).

### 9.6 Invalid and duplicate requests

- **Invalid:** refused as early and cheaply as possible: shape in `Api`, checksum before the database, plan rules before the insert, constraints as a last line.
- **Duplicate chunk:** recognised by **position + content hash**. A different hash at the same position is never "fixed" silently.
- **Duplicate complete:** recognised by **session status**, returning the original result.
- **Duplicate create:** not recognised (a deliberate choice, Part 10).

### 9.7 What must stay consistent

1. A published video's bytes hash to `videos.sha256`.
2. Each session publishes at most one video.
3. `status = COMPLETED` ⇔ a video exists for the session ⇔ `completed_at` is set.
4. A stored chunk is never modified.
5. Chunk sizes follow the session's plan.

Rules 2 and 3 are protected by the lock, the transaction and `UNIQUE`; rule 4 by never issuing an `UPDATE` on chunk rows (and the conflict response); rule 5 by Java plus the `octet_length` `CHECK`; rule 1 by the whole-file hash.

### 9.8 Avoiding lost or corrupted information

- **Lost:** a `201` is sent only after commit. All progress lives in PostgreSQL, so an app restart loses nothing.
- **Corrupted in transit:** per-chunk SHA-256.
- **Corrupted by client mistakes:** `CHUNK_CONFLICT` plus the whole-file SHA-256.
- **Deleted by mistake:** `videos.upload_id` references the session **without** cascade, so the chunks of a live video cannot be cascaded away.

### 9.9 How the design behaves as users and data grow

| Grows | Effect in the project | First fix |
|---|---|---|
| Video size | DB size and WAL volume explode; complete holds its lock longer | Object storage; async verification |
| Concurrent uploads | One connection per request; 16 threads | Connection pool; more app instances (they are stateless) |
| Viewers | Every play reads from PostgreSQL | CDN in front; bytes in object storage |
| Abandoned sessions | Chunks stay forever | Cleanup job using a partial index on `expires_at` |

### 9.10 What is simple now and what would trigger a redesign

| Simple now | Redesign trigger |
|---|---|
| Bytes in `bytea` | Database size above a few hundred GB, or backup time hurting |
| Hash inside the lock | Complete taking more than a few seconds (files over ~1 GB) |
| Lazy expiry, no cleanup | Measurable storage held by expired sessions |
| One connection per request | Connection setup showing up in latency, or `too many connections` |
| Serve the original file | Viewers on slow networks buffering → transcoding + adaptive bitrate |
| Header-based identity | Anything public → real authentication |

**Topics that do not apply to this project:** consensus algorithms, cross-region replication and sharding are interview-scale discussions only (Part 11). The project has one database and one app on purpose.

---

## Part 10 — Failures, edge cases and trade-offs

### 10.1 Concrete failure and edge-case scenarios

| Scenario | What the user sees | What the system does |
|---|---|---|
| Connection drops mid-chunk | The app's request fails | The transaction was not committed, so it rolls back. Progress still lists that chunk as missing; the app re-sends it |
| Response lost after commit | The app's request times out | The app retries and gets `200 ALREADY_RECEIVED`; one row |
| App restarts (killed by the OS) | Upload shows "paused" | The app stored the `uploadId`; `GET /uploads/{id}` tells it exactly what is missing |
| Server restarts | A few requests fail | Nothing in memory to lose; clients retry |
| Bit flip in transit | `400 CHUNK_CHECKSUM_MISMATCH` | Nothing stored; the app re-sends that chunk |
| App bug sends chunk 1 as chunk 0 | `409 CHUNK_CONFLICT` | The stored chunk is kept; the bug is surfaced, not hidden |
| App picks the wrong file midway | `422 FILE_CHECKSUM_MISMATCH` at complete | The session becomes `FAILED` and stays failed; the creator must start again |
| Double tap on Publish | Both taps show the same video | One `201`, one `200`, same id |
| Away for 3 days | `410 UPLOAD_EXPIRED` | The creator starts a new session (the chunks are not reused: honest limitation) |
| Last chunk wrong length | `400 CHUNK_SIZE_MISMATCH` | Nothing stored |
| Player asks beyond the end | `416` with `Content-Range: bytes */size` | Nothing streamed |
| Database down | `503` quickly | No hanging threads |
| Other channel probes an id | `404` | Same response as a truly missing id |

### 10.2 Design alternatives compared

**1. One big request vs chunked resumable upload**
- *Single request:* simplest, one call. Cost: any failure restarts everything; long requests tie up servers; there is no progress information.
- *Chunked:* each request is short and retryable. Cost: more requests, a session to manage, and assembly/verification logic.
- **Chosen:** chunked. *A single request is reasonable* for small files (thumbnails, avatars under a few MB).

**2. Server-chosen fixed chunk size vs client-chosen sizes**
- *Fixed, chosen by the server:* index × size gives the exact offset; sizes are easy to verify; playback can map bytes to chunks with one division. Cost: one size for all networks.
- *Client-chosen / variable:* the app can use small chunks on bad networks and big ones on Wi-Fi. Cost: you must store offsets, check overlaps and handle gaps.
- **Chosen:** fixed per session. *Variable sizes are reasonable* when clients vary a lot; a middle way is letting the client choose at session start, within limits.

**3. Bytes in PostgreSQL vs object storage**
- *PostgreSQL `bytea`:* one system, transactional with metadata. Cost: does not scale in size, backup, WAL or cost.
- *Object storage:* cheap, durable, huge, serves bytes directly to a CDN. Cost: not transactional with the database, so you need care (write the object first, then commit the metadata; clean up orphans).
- **Chosen:** PostgreSQL, because of the project constraint. *Object storage is the production answer.*

**4. Row locks vs advisory lock vs SERIALIZABLE**
- *`FOR SHARE` / `FOR UPDATE` on the session row:* explicit; parallel chunk writes; one completer. Cost: you must pick the lock modes correctly.
- *Advisory lock on the upload id:* works, but it is outside the data model and easy to forget on one code path.
- *SERIALIZABLE isolation:* the database detects anomalies for you, but transactions may abort and the app must retry them.
- **Chosen:** row locks. *SERIALIZABLE is reasonable* when the rule spans many rows that are hard to lock explicitly.

**5. Re-hash the whole file vs trust per-chunk hashes**
- *Trust chunks:* fast complete. Cost: misses chunks from the wrong file and misplaced chunks.
- *Re-hash:* proves the end-to-end result. Cost: reads every byte again.
- **Chosen:** re-hash. *At scale,* hash incrementally while chunks arrive in order, or verify asynchronously, or use a Merkle-style "hash of chunk hashes" that can be checked without reading the bytes.

**6. Lazy expiry vs a background sweeper**
- *Lazy:* no extra moving parts; uses the DB clock. Cost: expired data still takes space.
- *Sweeper job:* frees storage. Cost: another component; it must not delete a session someone is completing right now (it would take the same `FOR UPDATE` lock).
- **Chosen:** lazy for refusing writes; a sweeper is the **first thing to build next**.

**7. Chunks become the stored video vs assembling one file**
- *Keep chunks (chosen):* no 2× copy at complete; range reads touch only the needed chunks.
- *Assemble one object:* simpler for downstream tools (transcoders want one file). At scale, object storage "multipart upload" assembles server-side without copying through your app.

**8. Idempotent create (Idempotency-Key) vs not**
- *Key:* a retried create returns the same session. Cost: a key table plus expiry.
- *No key (chosen):* a retried create makes an empty extra session that expires harmlessly.
- *Keys are reasonable* when creation is expensive or visible (for example, if it reserved quota).

**9. 404 vs 403 for another channel's upload**
- *403:* honest about permissions, but confirms that the id exists.
- *404 (chosen):* leaks nothing.

**10. Hash inside the lock (chosen) vs asynchronous processing status**
- *Inside:* one transaction; easy to prove correct. Cost: the lock is held for as long as hashing takes.
- *Async:* short transactions (`UPLOADING → VERIFYING → COMPLETED`), and it matches how a transcoding pipeline would work anyway. Cost: more states and a worker.

### 10.3 Honest limitations

- No real authentication; anyone can claim a channel handle.
- Bytes live in PostgreSQL; there is a 50 MiB default limit.
- No transcoding, no adaptive streaming, no CDN, no thumbnails.
- Expired sessions are not cleaned up; their chunks cannot be reused by a new session.
- The whole file is hashed while holding the session lock.
- One database connection per request; no pool.
- Session creation is not idempotent.
- `GET /videos/{id}/content` does not support `HEAD` or multi-range requests.
- Not load-tested; no performance claims.

---

## Part 11 — How the design could scale

### Stage 1 — What the Java + PostgreSQL version can reasonably handle

A few users uploading files of tens of MB on one machine. That is enough to observe every correctness property: retries, conflicts, races, resume, expiry. No benchmark was run, so **no throughput number is claimed**.

### Stage 2 — What becomes slow or fragile first

1. **Database size and WAL volume** from storing bytes.
2. **Complete latency** for big files (hashing inside the lock).
3. **Connection setup** per request.
4. **Storage leaks** from abandoned sessions.
5. **Playback from the database**: every view reads chunk rows.

### Stage 3 — What to measure to confirm it

| Suspect | Measure |
|---|---|
| Bytes in DB | Database size, WAL bytes per second, backup duration |
| Complete latency | p50/p99 duration of `POST …/complete`; lock wait time (`pg_stat_activity`, `pg_locks`) |
| Connections | Connection count; time spent in `DriverManager.getConnection` |
| Leaks | Bytes in `upload_chunks` whose session is expired and not completed |
| Playback | Requests and bytes per second on `/content`; database CPU and I/O |

### Stage 4 — The first practical improvements

1. **A connection pool** (for example HikariCP) — tiny change, removes connection setup.
2. **A cleanup job** for expired sessions, with a partial index on `expires_at`; it takes the same `FOR UPDATE` lock as complete.
3. **Move bytes to object storage** — the biggest single change: the database keeps only `(upload_id, chunk_index, size, sha256, object_key)`. The rules in `UploadService` stay the same; only the byte store changes.

### Stage 5 — Later changes at much larger scale (all future design options)

| Change | Why | Trade-off |
|---|---|---|
| **Direct-to-storage uploads with signed URLs** | App servers stop carrying 28–85 Gbit/s | The client talks to two systems; you need a callback or a check to learn that a chunk landed |
| **Async verification + transcoding pipeline** (queue + workers) | Short locks; renditions such as 240p–4K; HLS/DASH segments | More states (`PROCESSING`, `READY`); eventual consistency ("your video is processing") |
| **CDN for segments** | Egress of ~5.6 Tbit/s; start-up time | Cache invalidation; cost; private videos need signed URLs |
| **Adaptive bitrate streaming** | Slow networks get a lower quality instead of buffering | Several stored copies (more storage) |
| **Shard metadata by video id / channel id** | Write and storage growth beyond one primary | Cross-shard queries ("all videos of channel X" is easy only if you shard by channel) |
| **Regional upload endpoints** | A creator in India uploads to a nearby region | Replicating to other regions; deciding where the "truth" lives |
| **Metadata cache** | Hot videos' metadata read millions of times | Staleness after edits |

**Adding components is not automatically better.** Each box above adds failure modes, operational cost and consistency questions. You add one when a measurement from Stage 3 says you need it, not before.

---

## Part 12 — Complete working Java project

### 12.1 Folder tree

```
youtubeSD/
├── README.md
├── GUIDE.md                       ← this guide
├── .github/workflows/ci.yml       ← tests + Docker build on every push
├── .dockerignore
├── .gitignore
├── Dockerfile
├── compose.yaml
├── pom.xml
├── db/
│   └── schema.sql
└── src/
    ├── main/java/learning/youtube/
    │   ├── Main.java
    │   ├── Api.java
    │   ├── UploadService.java        ← the unique feature
    │   ├── VideoService.java
    │   ├── UploadRepository.java
    │   ├── VideoRepository.java
    │   ├── Db.java
    │   ├── ChunkPlan.java
    │   ├── ByteRange.java
    │   ├── Models.java
    │   └── Failure.java
    └── test/java/learning/youtube/
        ├── ChunkPlanTest.java
        ├── ByteRangeTest.java
        └── UploadIntegrationTest.java
```

Suggested reading order: `schema.sql` → `ChunkPlan` → `UploadService` → `UploadRepository` → `Api` → the rest.

---

### `pom.xml`

- **Importance:** without it Maven cannot compile the code, fetch the PostgreSQL driver and Jackson, run the tests, or build the runnable jar the Dockerfile copies.
- **Purpose:** declares Java 21, three dependencies (PostgreSQL JDBC, Jackson, JUnit 5 for tests), and the shade plugin that packs everything into one `youtube-upload.jar`.
- **Connections:** used by `Dockerfile` (`mvn package`); `mainClass` points to `learning.youtube.Main`.
- **What to notice:** the HTTP server is **not** a dependency; it comes with the JDK (`com.sun.net.httpserver`). The `ServicesResourceTransformer` keeps the driver discoverable inside the merged jar.

**File: `pom.xml`**

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>

  <groupId>learning</groupId>
  <artifactId>youtube-upload</artifactId>
  <version>1.0.0</version>

  <properties>
    <maven.compiler.release>21</maven.compiler.release>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
  </properties>

  <dependencies>
    <!-- PostgreSQL JDBC driver. The HTTP server comes from the JDK itself. -->
    <dependency>
      <groupId>org.postgresql</groupId>
      <artifactId>postgresql</artifactId>
      <version>42.7.4</version>
    </dependency>
    <!-- Reads and writes JSON. Used only in Api.java. -->
    <dependency>
      <groupId>com.fasterxml.jackson.core</groupId>
      <artifactId>jackson-databind</artifactId>
      <version>2.17.2</version>
    </dependency>
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>5.11.4</version>
      <scope>test</scope>
    </dependency>
  </dependencies>

  <build>
    <finalName>youtube-upload</finalName>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-compiler-plugin</artifactId>
        <version>3.13.0</version>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <version>3.5.2</version>
      </plugin>
      <plugin>
        <!-- Builds one runnable jar that contains the driver and Jackson. -->
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-shade-plugin</artifactId>
        <version>3.6.0</version>
        <executions>
          <execution>
            <phase>package</phase>
            <goals><goal>shade</goal></goals>
            <configuration>
              <createDependencyReducedPom>false</createDependencyReducedPom>
              <transformers>
                <transformer implementation="org.apache.maven.plugins.shade.resource.ManifestResourceTransformer">
                  <mainClass>learning.youtube.Main</mainClass>
                </transformer>
                <!-- Keeps the driver's service file so DriverManager finds PostgreSQL inside the fat jar. -->
                <transformer implementation="org.apache.maven.plugins.shade.resource.ServicesResourceTransformer"/>
              </transformers>
              <filters>
                <filter>
                  <artifact>*:*</artifact>
                  <excludes>
                    <!-- Signature files from signed dependencies make a merged jar refuse to start. -->
                    <exclude>META-INF/*.SF</exclude>
                    <exclude>META-INF/*.DSA</exclude>
                    <exclude>META-INF/*.RSA</exclude>
                  </excludes>
                </filter>
              </filters>
            </configuration>
          </execution>
        </executions>
      </plugin>
    </plugins>
  </build>
</project>
```

---

### `Dockerfile`

- **Importance:** builds the app image that `compose.yaml` runs. Without it there is no `app` container.
- **Purpose:** a two-stage build. Stage 1 (Maven + JDK) compiles and runs the unit tests; stage 2 holds only a Java runtime and the jar.
- **Connections:** copies `pom.xml` and `src/`; produces `/app/youtube-upload.jar`; started by `compose.yaml`.
- **What to notice:** `dependency:go-offline` runs before `COPY src`, so editing Java code does not re-download dependencies. The container runs as an unprivileged user (`10001`). If any unit test fails, the image is not built.

**File: `Dockerfile`**

```dockerfile
# Stage 1: compile, run the unit tests, and build one runnable jar.
# UploadIntegrationTest is skipped here because it only runs when TEST_DB_URL is set.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
# Download dependencies in their own layer, so editing Java code does not re-download them.
RUN mvn -B -q dependency:go-offline
COPY src src
RUN mvn -B -q package

# Stage 2: only a Java runtime and the jar. No Maven, no source code.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/youtube-upload.jar /app/youtube-upload.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/youtube-upload.jar"]
```

---

### `compose.yaml`

- **Importance:** the one command that starts the whole system. Without it you would start PostgreSQL, create the database, load the schema and wire the app by hand.
- **Purpose:** defines `db` (PostgreSQL 16, schema loaded on first start, health check) and `app` (built from the Dockerfile, configured by environment variables, started only after the database is healthy).
- **Connections:** mounts `db/schema.sql`; passes settings read by `Main.java`; exposes 8080 (API) and 5433 (PostgreSQL, for `psql` and the integration test).
- **What to notice:** `depends_on: condition: service_healthy` prevents the app from starting before PostgreSQL accepts connections. The schema runs **only** when the volume is empty, so after changing `schema.sql` you must run `docker compose down -v`.

**File: `compose.yaml`**

```yaml
# Two containers: PostgreSQL and the Java app. Nothing else.
name: youtube   # fixed project name, so the network is always youtube_default whatever the folder is called
services:
  db:
    image: postgres:16-alpine
    environment:
      POSTGRES_DB: youtube
      POSTGRES_USER: youtube
      POSTGRES_PASSWORD: learning-only   # a demo password; never reuse it anywhere real
    volumes:
      # Runs only when the data volume is empty (the first start, or after "down -v").
      - ./db/schema.sql:/docker-entrypoint-initdb.d/01-schema.sql:ro
      - pgdata:/var/lib/postgresql/data
    ports:
      # 5433 on your machine, so it does not clash with a PostgreSQL you may already run.
      - "5433:5432"
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U youtube -d youtube"]
      interval: 2s
      timeout: 3s
      retries: 30

  app:
    build: .
    environment:
      DB_URL: jdbc:postgresql://db:5432/youtube
      DB_USER: youtube
      DB_PASSWORD: learning-only
      CHUNK_SIZE_BYTES: "262144"      # 256 KiB, small on purpose so the demo has several chunks
      MAX_VIDEO_BYTES: "52428800"     # 50 MiB
      UPLOAD_TTL_MINUTES: "1440"      # 24 hours
      PORT: "8080"
    ports:
      - "8080:8080"
    depends_on:
      db:
        condition: service_healthy

volumes:
  pgdata:
```

---

### `.dockerignore` and `.gitignore`

- **Importance:** small but practical. They keep build output and demo files (`sample.mp4`, `chunk-*`) out of the image build context and out of Git.
- **Purpose:** lists paths to skip.
- **Connections:** `.dockerignore` is read by `docker compose build`; `.gitignore` by Git.
- **What to notice:** without `.dockerignore`, a large `sample.mp4` in the folder would be sent to the Docker daemon on every build.

**File: `.dockerignore`**

```text
target/
.git/
.idea/
sample.mp4
chunk-*
played.bin
```

**File: `.gitignore`**

```text
target/
*.iml
.idea/
sample.mp4
chunk-*
played.bin
```

---

### `db/schema.sql`

- **Importance:** **critical.** It is where the last-line correctness rules live: the chunk primary key, `videos.upload_id UNIQUE`, the plan `CHECK`. If the Java code had a bug, these would still stop duplicates.
- **Purpose:** creates the 4 tables and seeds two channels.
- **Connections:** loaded by PostgreSQL via `compose.yaml`; every SQL statement in `UploadRepository` and `VideoRepository` targets these tables.
- **What to notice:** `chunk_size` is stored per session; `PRIMARY KEY (upload_id, chunk_index)`; `ON DELETE CASCADE` on chunks but **not** on `videos.upload_id`.

**File: `db/schema.sql`**

```sql
-- YouTube learning project: resumable video uploads.
-- PostgreSQL runs this file once, the first time the database volume is created.

-- A channel is "who owns the video". The project has no login, so two demo channels are
-- seeded here and callers name theirs in the X-Channel header.
CREATE TABLE channels (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    handle     text NOT NULL UNIQUE CHECK (handle ~ '^[a-z0-9_]{3,30}$'),
    created_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO channels (handle) VALUES ('cooking_with_asha'), ('travel_ravi');

-- One row per upload attempt. It records the promise the client made up front
-- (size, whole-file checksum) and the chunk size the server chose, so every later
-- chunk can be checked against that promise.
CREATE TABLE upload_sessions (
    id             uuid PRIMARY KEY,
    channel_id     bigint NOT NULL REFERENCES channels (id),
    title          text NOT NULL CHECK (length(title) BETWEEN 1 AND 100),
    content_type   text NOT NULL CHECK (content_type LIKE 'video/%'),
    total_bytes    bigint NOT NULL CHECK (total_bytes > 0),
    -- Stored per session on purpose: if the server's default chunk size changes
    -- tomorrow, sessions already in progress keep the size they started with.
    chunk_size     integer NOT NULL CHECK (chunk_size > 0),
    total_chunks   integer NOT NULL CHECK (total_chunks > 0),
    file_sha256    text NOT NULL CHECK (file_sha256 ~ '^[0-9a-f]{64}$'),
    status         text NOT NULL DEFAULT 'UPLOADING'
                   CHECK (status IN ('UPLOADING', 'COMPLETED', 'FAILED')),
    failure_reason text,
    created_at     timestamptz NOT NULL DEFAULT now(),
    expires_at     timestamptz NOT NULL,
    completed_at   timestamptz,
    -- The chunk count must agree with the size. Integer division rounds up here.
    CHECK (total_chunks = (total_bytes + chunk_size - 1) / chunk_size),
    CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL)),
    CHECK ((status = 'FAILED') = (failure_reason IS NOT NULL)),
    CHECK (expires_at > created_at)
);

-- One row per received chunk. The primary key (upload_id, chunk_index) is the heart of
-- the feature: a chunk index can be stored at most once, which makes retries safe, and
-- the same index answers "which chunks do you already have?" and "give me chunks 3..5".
CREATE TABLE upload_chunks (
    upload_id   uuid NOT NULL REFERENCES upload_sessions (id) ON DELETE CASCADE,
    chunk_index integer NOT NULL CHECK (chunk_index >= 0),
    size_bytes  integer NOT NULL CHECK (size_bytes > 0),
    sha256      text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    data        bytea NOT NULL CHECK (octet_length(data) = size_bytes),
    received_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (upload_id, chunk_index)
);

-- A published video. Its bytes are the chunks of the upload that produced it, so
-- completing an upload does not copy the file a second time.
CREATE TABLE videos (
    id           uuid PRIMARY KEY,
    channel_id   bigint NOT NULL REFERENCES channels (id),
    -- UNIQUE is the last line of defence: even if two "complete" calls slipped past the
    -- row lock, the database would refuse a second video for the same upload.
    -- No ON DELETE CASCADE: you cannot delete an upload session whose chunks are a live video.
    upload_id    uuid NOT NULL UNIQUE REFERENCES upload_sessions (id),
    title        text NOT NULL,
    content_type text NOT NULL,
    size_bytes   bigint NOT NULL CHECK (size_bytes > 0),
    chunk_size   integer NOT NULL CHECK (chunk_size > 0),
    sha256       text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    published_at timestamptz NOT NULL DEFAULT now()
);
```

---

### `Main.java`

- **Importance:** the entry point. Without it nothing starts.
- **Purpose:** reads environment variables, builds every object, connects them (manual dependency injection), starts the server, and registers a shutdown hook.
- **Connections:** creates `Db`, both repositories, both services and `Api`.
- **What to notice:** there is no framework magic; the whole object graph is visible in about 15 lines. Defaults let you run it outside Docker too.

**File: `src/main/java/learning/youtube/Main.java`**

```java
package learning.youtube;

/**
 * Builds the objects, connects them, and starts the HTTP server. No logic of its own.
 * Every setting is an environment variable so compose.yaml can change it without a rebuild.
 */
public final class Main {

    private Main() {}

    public static void main(String[] args) throws Exception {
        Db db = new Db(
                env("DB_URL", "jdbc:postgresql://localhost:5432/youtube"),
                env("DB_USER", "youtube"),
                env("DB_PASSWORD", "learning-only"));

        UploadRepository uploadRepository = new UploadRepository();
        VideoRepository videoRepository = new VideoRepository();

        // 256 KiB chunks keep the demo small enough to follow by hand. Real uploaders use
        // several MiB per chunk so that per-request overhead is small compared with the data.
        int chunkSize = Integer.parseInt(env("CHUNK_SIZE_BYTES", "262144"));
        long maxVideoBytes = Long.parseLong(env("MAX_VIDEO_BYTES", "52428800"));   // 50 MiB
        int ttlMinutes = Integer.parseInt(env("UPLOAD_TTL_MINUTES", "1440"));       // 24 hours

        UploadService uploads = new UploadService(db, uploadRepository, videoRepository,
                chunkSize, maxVideoBytes, ttlMinutes);
        VideoService videos = new VideoService(db, uploadRepository, videoRepository);
        Api api = new Api(uploads, videos, db);

        int port = Integer.parseInt(env("PORT", "8080"));
        api.start(port);
        Runtime.getRuntime().addShutdownHook(new Thread(api::stop));
        System.out.println("YouTube upload service listening on port " + port
                + " (chunk size " + chunkSize + " bytes)");
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
```

---

### `Db.java`

- **Importance:** every database call goes through it. It is also where you can **see** transaction boundaries.
- **Purpose:** opens connections with timeouts; runs work either with auto-commit (`read`) or inside one transaction that commits or rolls back (`inTransaction`).
- **Connections:** used by both services (they choose `read` or `inTransaction`) and by `Api.sendHealth`.
- **What to notice:** `connectTimeout=3` turns "database down" into a fast `503`. The rollback catches both `SQLException` and `RuntimeException`, so a thrown `Failure` also undoes the transaction.

**File: `src/main/java/learning/youtube/Db.java`**

```java
package learning.youtube;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/**
 * Opens connections and runs a piece of work either on its own or inside one transaction.
 * Repositories never start or end transactions; services decide by calling read(...) or
 * inTransaction(...). That way you can see every transaction boundary in UploadService.
 */
final class Db {

    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final String url;
    private final Properties properties = new Properties();

    Db(String url, String user, String password) {
        this.url = url;
        properties.setProperty("user", user);
        properties.setProperty("password", password);
        // If PostgreSQL is down we want a quick 503, not a request thread stuck for minutes.
        properties.setProperty("connectTimeout", "3");
        properties.setProperty("socketTimeout", "30");
    }

    // A fresh connection per request is slow under real load. A pool (HikariCP) is the
    // obvious upgrade, but it is left out so the code stays small and the boundaries obvious.
    Connection open() throws SQLException {
        return DriverManager.getConnection(url, properties);
    }

    /** Reads with auto-commit: each statement stands alone. */
    <T> T read(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            return work.run(connection);
        }
    }

    /**
     * Everything inside commits together or not at all. We keep PostgreSQL's default
     * READ COMMITTED isolation; the races in this project are settled by row locks
     * (FOR SHARE / FOR UPDATE) and by primary/unique keys, not by a stricter level.
     */
    <T> T inTransaction(Work<T> work) throws SQLException {
        try (Connection connection = open()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            }
        }
    }
}
```

**Explained:** `@FunctionalInterface` marks `Work<T>` as an interface with exactly one method, so callers can pass a lambda such as `c -> repo.findSession(c, id)`. `inTransaction` is the classic *execute-around* pattern: it owns the boilerplate (open, `setAutoCommit(false)`, commit, rollback, close), and your lambda contains only the work.

---

### `Failure.java`

- **Importance:** the single way business rules say "no". Without it, services would need to know about HTTP, or `Api` would need to guess statuses.
- **Purpose:** an unchecked exception carrying HTTP status, error code, message and optional details.
- **Connections:** thrown by `UploadService` and `VideoService`; caught in `Api.handle` and turned into JSON.
- **What to notice:** `details` lets an error carry useful data, such as `missingChunks` on `CHUNKS_MISSING` or `storedSha256` on `CHUNK_CONFLICT`.

**File: `src/main/java/learning/youtube/Failure.java`**

```java
package learning.youtube;

import java.util.Map;

/**
 * A request we refuse on purpose. It carries everything the API needs to answer:
 * the HTTP status, a stable machine-readable code, a human message, and optional extra
 * fields (for example the list of missing chunks).
 *
 * Services throw it; only Api.java turns it into JSON. That keeps HTTP details out of
 * the business rules while still letting the rules choose the right status.
 */
final class Failure extends RuntimeException {

    final int status;
    final String code;
    final Map<String, Object> details;

    Failure(int status, String code, String message) {
        this(status, code, message, Map.of());
    }

    Failure(int status, String code, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }
}
```

---

### `Models.java`

- **Importance:** defines the exact JSON field names of the API and the shape of rows read from the database.
- **Purpose:** groups small immutable `record`s: requests, responses and rows.
- **Connections:** Jackson in `Api` reads `CreateUploadRequest` and writes the response records; repositories return `SessionRow` and `VideoRow`; services build responses.
- **What to notice:** `SessionRow.expired` is computed **by PostgreSQL** (`expires_at <= now()`), not by the Java clock. `SessionRow.plan()` turns a row into a `ChunkPlan`.

**File: `src/main/java/learning/youtube/Models.java`**

```java
package learning.youtube;

import java.util.List;
import java.util.UUID;

/**
 * The shapes of data that cross a boundary: JSON in, JSON out, and rows read from the database.
 * Plain records, no behaviour. Jackson turns them into JSON field-by-field using the component
 * names, so the names here are exactly the names in the API documentation.
 * Timestamps are ISO-8601 strings to avoid an extra Jackson module.
 */
final class Models {

    private Models() {}

    // ---- Requests ---------------------------------------------------------------------

    /** Body of POST /uploads. */
    record CreateUploadRequest(String title, String contentType, Long totalBytes, String fileSha256) {}

    // ---- Responses --------------------------------------------------------------------

    record UploadCreated(UUID uploadId, String status, long totalBytes, int chunkSize, int totalChunks,
                         String expiresAt, String chunkUrlTemplate) {}

    /** result is STORED (first time) or ALREADY_RECEIVED (a safe retry of the same bytes). */
    record ChunkReceipt(UUID uploadId, int chunkIndex, String result, int receivedChunks, int totalChunks) {}

    /**
     * What a client needs to resume: how far it got and exactly which chunks are still missing.
     * state is UPLOADING, EXPIRED, COMPLETED or FAILED. EXPIRED is worked out at read time.
     */
    record UploadProgress(UUID uploadId, String state, long totalBytes, int chunkSize, int totalChunks,
                          int receivedChunks, long receivedBytes, List<String> missingChunks,
                          String expiresAt, UUID videoId, String failureReason) {}

    /** alreadyCompleted=true means this call was a retry and changed nothing. */
    record CompleteResult(UUID videoId, UUID uploadId, boolean alreadyCompleted, VideoView video) {}

    record VideoView(UUID id, String channel, String title, String contentType, long sizeBytes,
                     String sha256, String publishedAt, String contentUrl) {}

    record Health(String status, String database) {}

    // ---- Rows -------------------------------------------------------------------------

    /** An upload_sessions row plus "has it expired?" computed by PostgreSQL's clock. */
    record SessionRow(UUID id, long channelId, String title, String contentType, long totalBytes,
                      int chunkSize, int totalChunks, String fileSha256, String status,
                      String failureReason, String expiresAt, boolean expired) {

        ChunkPlan plan() {
            return new ChunkPlan(totalBytes, chunkSize);
        }
    }

    record VideoRow(UUID id, long channelId, String channelHandle, UUID uploadId, String title,
                    String contentType, long sizeBytes, int chunkSize, String sha256, String publishedAt) {}
}
```

**Explained:** a `record` is a compact immutable class: Java generates the constructor, the getters (`title()`, not `getTitle()`), `equals`, `hashCode` and `toString`. Jackson (2.12+) maps JSON fields to record components by name. `totalBytes` is a `Long` (not `long`) in the request so that a missing field arrives as `null` and becomes a validation message instead of silently becoming 0.

---

### `ChunkPlan.java`

- **Importance:** the arithmetic every rule depends on. One off-by-one here would reject valid last chunks or accept short ones.
- **Purpose:** total chunks, the expected size of each chunk, which chunk holds a byte, and compact missing ranges.
- **Connections:** used by `UploadService` (sizes, missing list), `VideoService` (byte → chunk), `Models.SessionRow.plan()`; tested by `ChunkPlanTest`.
- **What to notice:** rounding up with `(total + size - 1) / size`, the same formula as the `CHECK` in `schema.sql`, so Java and the database agree.

**File: `src/main/java/learning/youtube/ChunkPlan.java`**

```java
package learning.youtube;

import java.util.ArrayList;
import java.util.List;

/**
 * The arithmetic of splitting one file into fixed-size chunks. No database, no HTTP,
 * so it is easy to unit-test and easy to reason about.
 *
 * Example: 600,000 bytes with 262,144-byte chunks gives 3 chunks:
 * index 0 and 1 are 262,144 bytes each, and index 2 (the last one) is 75,712 bytes.
 */
record ChunkPlan(long totalBytes, int chunkSize) {

    ChunkPlan {
        if (totalBytes <= 0 || chunkSize <= 0) {
            throw new IllegalArgumentException("totalBytes and chunkSize must be positive");
        }
    }

    int totalChunks() {
        // Round up: a 1-byte remainder still needs its own chunk.
        return Math.toIntExact((totalBytes + chunkSize - 1) / chunkSize);
    }

    /** Every chunk is full-sized except possibly the last one. */
    int expectedSize(int index) {
        if (index < 0 || index >= totalChunks()) {
            throw new IllegalArgumentException("chunk index out of range: " + index);
        }
        if (index < totalChunks() - 1) {
            return chunkSize;
        }
        long remainder = totalBytes - (long) chunkSize * (totalChunks() - 1);
        return Math.toIntExact(remainder);
    }

    /** Which chunk holds this byte? Used to serve a byte range from stored chunks. */
    int chunkOf(long byteOffset) {
        return Math.toIntExact(byteOffset / chunkSize);
    }

    /**
     * Turns the sorted list of received indexes into the gaps the client still has to send,
     * written compactly: received [0, 1, 4] out of 7 becomes ["2-3", "5-6"].
     * A resuming client reads this and sends only what is listed.
     */
    static List<String> missingRanges(int totalChunks, List<Integer> receivedSorted) {
        List<String> gaps = new ArrayList<>();
        int next = 0;
        for (int received : receivedSorted) {
            if (received > next) {
                gaps.add(label(next, received - 1));
            }
            next = Math.max(next, received + 1);
        }
        if (next < totalChunks) {
            gaps.add(label(next, totalChunks - 1));
        }
        return gaps;
    }

    private static String label(int from, int to) {
        return from == to ? Integer.toString(from) : from + "-" + to;
    }
}
```

**Explained:** the block `ChunkPlan { … }` without parentheses is a *compact constructor*: validation that runs before the fields are set. `missingRanges` walks the sorted received list once: every jump between `next` and a received index is a gap.

---

### `ByteRange.java`

- **Importance:** makes playback work the way real video players expect (start fast, seek without downloading everything).
- **Purpose:** turns a `Range` header into one of three decisions: `FULL`, `PARTIAL(start, end)` or `UNSATISFIABLE`.
- **Connections:** called by `VideoService.prepare`; tested by `ByteRangeTest`.
- **What to notice:** the order of checks matters: "start ≥ size → 416" must come before "end < start → ignore". (A test caught exactly this bug while this project was being built.)

**File: `src/main/java/learning/youtube/ByteRange.java`**

```java
package learning.youtube;

/**
 * Decides what to do with an HTTP "Range" header when a player asks for part of a video.
 * A video player rarely downloads the whole file: it asks for "bytes=0-1048575", then the
 * next piece, and jumps ahead with a new range when the viewer seeks.
 *
 * Supported forms (one range only):
 *   bytes=100-199   bytes 100 to 199 inclusive
 *   bytes=100-      from byte 100 to the end
 *   bytes=-500      the last 500 bytes
 *
 * HTTP lets a server ignore a Range header it does not understand and simply send the
 * whole file, so malformed or multi-range headers become FULL. A range that starts past
 * the end of the file is UNSATISFIABLE (HTTP 416), because ignoring it would hide a real
 * client bug.
 */
record ByteRange(long start, long end) {

    enum Kind { FULL, PARTIAL, UNSATISFIABLE }

    record Decision(Kind kind, ByteRange range) {}

    long length() {
        return end - start + 1;
    }

    static Decision decide(String header, long size) {
        Decision full = new Decision(Kind.FULL, new ByteRange(0, size - 1));
        if (header == null || header.isBlank()) {
            return full;
        }
        String value = header.trim();
        if (!value.startsWith("bytes=") || value.contains(",")) {
            return full;
        }
        String spec = value.substring("bytes=".length()).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return full;
        }
        String left = spec.substring(0, dash).trim();
        String right = spec.substring(dash + 1).trim();
        try {
            if (left.isEmpty()) {
                // Suffix form: the last N bytes.
                if (right.isEmpty()) {
                    return full;
                }
                long suffix = Long.parseLong(right);
                if (suffix <= 0) {
                    return new Decision(Kind.UNSATISFIABLE, null);
                }
                long start = Math.max(0, size - suffix);
                return new Decision(Kind.PARTIAL, new ByteRange(start, size - 1));
            }
            long start = Long.parseLong(left);
            // Check this before "end < start": for "bytes=1000-" on a 1000-byte file the
            // open end becomes 999, and we must answer 416, not quietly send the whole file.
            if (start >= size) {
                return new Decision(Kind.UNSATISFIABLE, null);
            }
            long end = right.isEmpty() ? size - 1 : Long.parseLong(right);
            if (start < 0 || end < start) {
                return full;
            }
            // Asking for more than exists is fine; we trim to the real end of the file.
            return new Decision(Kind.PARTIAL, new ByteRange(start, Math.min(end, size - 1)));
        } catch (NumberFormatException notANumber) {
            return full;
        }
    }
}
```

---

### `UploadRepository.java`

- **Importance:** every SQL statement of the unique feature: the two lock modes, the at-most-once insert, the ordered streaming read.
- **Purpose:** reads and writes `channels`, `upload_sessions` and `upload_chunks`. No decisions.
- **Connections:** used by `UploadService` (everything) and `VideoService` (`countChunksBetween`, `forEachChunk`); every method receives the caller's `Connection` so it joins the caller's transaction.
- **What to notice:** `lockSessionShared` vs `lockSessionExclusive` differ by two words of SQL but define the whole concurrency design. `insertChunkIfAbsent` returns a boolean instead of throwing on duplicates. `forEachChunk` streams with `setFetchSize(4)`.

**File: `src/main/java/learning/youtube/UploadRepository.java`**

```java
package learning.youtube;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * All SQL for upload sessions and their chunks. No business rules here: it answers
 * questions and writes rows. Every method receives the Connection from the caller, so the
 * caller (a service) decides which statements share a transaction.
 */
final class UploadRepository {

    /** Called once per chunk, in index order. */
    @FunctionalInterface
    interface ChunkVisitor {
        void accept(int index, byte[] data) throws IOException;
    }

    private static final String SESSION_COLUMNS = """
            id, channel_id, title, content_type, total_bytes, chunk_size, total_chunks,
            file_sha256, status, failure_reason, expires_at, expires_at <= now() AS expired
            """;

    Long findChannelId(Connection c, String handle) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM channels WHERE handle = ?")) {
            ps.setString(1, handle);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    /** Creates the session and returns its expiry, computed with the database clock. */
    String insertSession(Connection c, UUID id, long channelId, String title, String contentType,
                         ChunkPlan plan, String fileSha256, int ttlMinutes) throws SQLException {
        String sql = """
                INSERT INTO upload_sessions
                    (id, channel_id, title, content_type, total_bytes, chunk_size, total_chunks,
                     file_sha256, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, now() + make_interval(mins => ?))
                RETURNING expires_at
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            ps.setLong(2, channelId);
            ps.setString(3, title);
            ps.setString(4, contentType);
            ps.setLong(5, plan.totalBytes());
            ps.setInt(6, plan.chunkSize());
            ps.setInt(7, plan.totalChunks());
            ps.setString(8, fileSha256);
            ps.setInt(9, ttlMinutes);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getObject(1, java.time.OffsetDateTime.class).toInstant().toString();
            }
        }
    }

    /** Plain read, no lock. Good enough for showing progress. */
    Models.SessionRow findSession(Connection c, UUID id) throws SQLException {
        return selectSession(c, id, "");
    }

    /**
     * FOR SHARE: many chunk uploads for the same session may hold this at the same time,
     * but "complete" (which takes FOR UPDATE) has to wait for them, and they have to wait
     * for it. So a chunk can never sneak in while the file is being verified.
     */
    Models.SessionRow lockSessionShared(Connection c, UUID id) throws SQLException {
        return selectSession(c, id, " FOR SHARE");
    }

    /** FOR UPDATE: only one "complete" call per session can run at a time. */
    Models.SessionRow lockSessionExclusive(Connection c, UUID id) throws SQLException {
        return selectSession(c, id, " FOR UPDATE");
    }

    private Models.SessionRow selectSession(Connection c, UUID id, String lockClause) throws SQLException {
        String sql = "SELECT " + SESSION_COLUMNS + " FROM upload_sessions WHERE id = ?" + lockClause;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Models.SessionRow(
                        rs.getObject("id", UUID.class),
                        rs.getLong("channel_id"),
                        rs.getString("title"),
                        rs.getString("content_type"),
                        rs.getLong("total_bytes"),
                        rs.getInt("chunk_size"),
                        rs.getInt("total_chunks"),
                        rs.getString("file_sha256"),
                        rs.getString("status"),
                        rs.getString("failure_reason"),
                        rs.getObject("expires_at", java.time.OffsetDateTime.class).toInstant().toString(),
                        rs.getBoolean("expired"));
            }
        }
    }

    /**
     * Stores the chunk unless this index is already stored. Returns true if this call stored it.
     *
     * If two identical retries race, the second INSERT waits for the first transaction on the
     * primary key, then does nothing. The caller then reads the stored checksum to decide
     * between "same bytes, fine" and "different bytes, conflict".
     */
    boolean insertChunkIfAbsent(Connection c, UUID uploadId, int index, String sha256, byte[] data)
            throws SQLException {
        String sql = """
                INSERT INTO upload_chunks (upload_id, chunk_index, size_bytes, sha256, data)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (upload_id, chunk_index) DO NOTHING
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, uploadId);
            ps.setInt(2, index);
            ps.setInt(3, data.length);
            ps.setString(4, sha256);
            ps.setBytes(5, data);
            return ps.executeUpdate() == 1;
        }
    }

    String findChunkSha(Connection c, UUID uploadId, int index) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT sha256 FROM upload_chunks WHERE upload_id = ? AND chunk_index = ?")) {
            ps.setObject(1, uploadId);
            ps.setInt(2, index);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Sorted list of chunk indexes we hold. Served by the primary key index; no data is read. */
    List<Integer> receivedIndexes(Connection c, UUID uploadId) throws SQLException {
        List<Integer> indexes = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT chunk_index FROM upload_chunks WHERE upload_id = ? ORDER BY chunk_index")) {
            ps.setObject(1, uploadId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    indexes.add(rs.getInt(1));
                }
            }
        }
        return indexes;
    }

    long receivedBytes(Connection c, UUID uploadId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT coalesce(sum(size_bytes), 0) FROM upload_chunks WHERE upload_id = ?")) {
            ps.setObject(1, uploadId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    int countChunksBetween(Connection c, UUID uploadId, int from, int to) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT count(*) FROM upload_chunks WHERE upload_id = ? AND chunk_index BETWEEN ? AND ?")) {
            ps.setObject(1, uploadId);
            ps.setInt(2, from);
            ps.setInt(3, to);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /**
     * Walks chunks from..to in order without loading them all into memory.
     * The PostgreSQL driver only streams rows when auto-commit is off and a fetch size is set,
     * so callers run this inside db.inTransaction(...). With a fetch size of 4 and 256 KiB
     * chunks, about 1 MiB is buffered at a time.
     */
    void forEachChunk(Connection c, UUID uploadId, int from, int to, ChunkVisitor visitor) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT chunk_index, data FROM upload_chunks
                WHERE upload_id = ? AND chunk_index BETWEEN ? AND ?
                ORDER BY chunk_index
                """)) {
            ps.setFetchSize(4);
            ps.setObject(1, uploadId);
            ps.setInt(2, from);
            ps.setInt(3, to);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    try {
                        visitor.accept(rs.getInt(1), rs.getBytes(2));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }
        }
    }

    void markCompleted(Connection c, UUID uploadId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE upload_sessions SET status = 'COMPLETED', completed_at = now() WHERE id = ?")) {
            ps.setObject(1, uploadId);
            ps.executeUpdate();
        }
    }

    void markFailed(Connection c, UUID uploadId, String reason) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE upload_sessions SET status = 'FAILED', failure_reason = ? WHERE id = ?")) {
            ps.setString(1, reason);
            ps.setObject(2, uploadId);
            ps.executeUpdate();
        }
    }
}
```

**Main methods explained:**
- `insertSession` computes `expires_at` with `now() + make_interval(mins => ?)`, so the expiry uses the database clock and `RETURNING` hands it back without a second query.
- `insertChunkIfAbsent` — `executeUpdate() == 1` means "this call stored it".
- `forEachChunk` — the PostgreSQL driver only uses a server-side cursor when auto-commit is **off** and a fetch size is set; otherwise it loads every row into memory first. That is why callers use `db.inTransaction` even for reading. `IOException` from the visitor (a viewer disconnecting) is wrapped in `UncheckedIOException` so it can pass through the lambda; `Api` recognises it.

---

### `VideoRepository.java`

- **Importance:** creates the published video and finds it again (including "the video for this upload" when complete is repeated).
- **Purpose:** `INSERT` and two lookups on `videos`, joined with `channels` for the handle.
- **Connections:** used by `UploadService.complete` / `progress` and by `VideoService`.
- **What to notice:** `insertFromSession` copies the **verified** facts from the session row, so nothing in the video comes directly from the client at publish time.

**File: `src/main/java/learning/youtube/VideoRepository.java`**

```java
package learning.youtube;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

/** SQL for published videos. The video's bytes are read through UploadRepository.forEachChunk. */
final class VideoRepository {

    private static final String SELECT_VIDEO = """
            SELECT v.id, v.channel_id, ch.handle, v.upload_id, v.title, v.content_type,
                   v.size_bytes, v.chunk_size, v.sha256, v.published_at
            FROM videos v JOIN channels ch ON ch.id = v.channel_id
            """;

    /** Copies the verified facts from the session into a video row and returns it. */
    Models.VideoRow insertFromSession(Connection c, UUID videoId, Models.SessionRow session) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO videos (id, channel_id, upload_id, title, content_type, size_bytes, chunk_size, sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, videoId);
            ps.setLong(2, session.channelId());
            ps.setObject(3, session.id());
            ps.setString(4, session.title());
            ps.setString(5, session.contentType());
            ps.setLong(6, session.totalBytes());
            ps.setInt(7, session.chunkSize());
            ps.setString(8, session.fileSha256());
            ps.executeUpdate();
        }
        return findById(c, videoId);
    }

    Models.VideoRow findById(Connection c, UUID id) throws SQLException {
        return selectOne(c, SELECT_VIDEO + " WHERE v.id = ?", id);
    }

    Models.VideoRow findByUploadId(Connection c, UUID uploadId) throws SQLException {
        return selectOne(c, SELECT_VIDEO + " WHERE v.upload_id = ?", uploadId);
    }

    private Models.VideoRow selectOne(Connection c, String sql, UUID key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Models.VideoRow(
                        rs.getObject("id", UUID.class),
                        rs.getLong("channel_id"),
                        rs.getString("handle"),
                        rs.getObject("upload_id", UUID.class),
                        rs.getString("title"),
                        rs.getString("content_type"),
                        rs.getLong("size_bytes"),
                        rs.getInt("chunk_size"),
                        rs.getString("sha256"),
                        rs.getObject("published_at", OffsetDateTime.class).toInstant().toString());
            }
        }
    }
}
```

---

### `UploadService.java` — the unique feature

- **Importance:** **the most important file.** Every rule of Resumable Upload Sessions is here, in order: create, put chunk, progress, complete.
- **Purpose:** validates, checks checksums, enforces the chunk plan, tells retries from conflicts, handles expiry and ownership, verifies the whole file and publishes exactly once.
- **Connections:** called by `Api`; uses `Db` for transaction boundaries, `UploadRepository` and `VideoRepository` for SQL, `ChunkPlan` for arithmetic, `Failure` for refusals, and `VideoService.view` to shape the result.
- **What to notice:** (1) the checksum is checked **before** a transaction opens; (2) `putChunk` takes the shared lock, `complete` the exclusive one; (3) a checksum failure at complete **returns** a `Completion` so `FAILED` commits, and only then throws; (4) another channel's upload looks exactly like a missing one.

**File: `src/main/java/learning/youtube/UploadService.java`**

```java
package learning.youtube;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The unique feature lives here: Resumable Upload Sessions.
 *
 * The rules, in one place:
 *  1. The client declares size and whole-file SHA-256 up front; the server picks the chunk size.
 *  2. Each chunk carries its own SHA-256. Bad bytes are rejected before they touch the database.
 *  3. A chunk index is stored once. Re-sending identical bytes is a harmless retry;
 *     sending different bytes for a stored index is a conflict.
 *  4. Progress shows exactly which chunks are missing, so a client resumes instead of restarting.
 *  5. "Complete" runs once per session: it checks every chunk is present, re-hashes the whole
 *     file, and publishes exactly one video. Calling it again returns the same video.
 */
final class UploadService {

    /** The biggest chunk size the server may be configured with. Api.java uses it as a body limit. */
    static final int MAX_CHUNK_SIZE = 8 * 1024 * 1024;

    private final Db db;
    private final UploadRepository uploads;
    private final VideoRepository videos;
    private final int chunkSize;
    private final long maxVideoBytes;
    private final int ttlMinutes;

    UploadService(Db db, UploadRepository uploads, VideoRepository videos,
                  int chunkSize, long maxVideoBytes, int ttlMinutes) {
        if (chunkSize < 1024 || chunkSize > MAX_CHUNK_SIZE) {
            throw new IllegalArgumentException("chunk size must be between 1 KiB and 8 MiB");
        }
        this.db = db;
        this.uploads = uploads;
        this.videos = videos;
        this.chunkSize = chunkSize;
        this.maxVideoBytes = maxVideoBytes;
        this.ttlMinutes = ttlMinutes;
    }

    // ---- 1. Start a session -------------------------------------------------------------

    Models.UploadCreated create(String channelHandle, Models.CreateUploadRequest request) throws SQLException {
        List<String> problems = new ArrayList<>();
        String title = request.title() == null ? "" : request.title().trim();
        if (title.isEmpty() || title.length() > 100) {
            problems.add("title must be 1 to 100 characters");
        }
        String contentType = request.contentType() == null ? "" : request.contentType().trim().toLowerCase(Locale.ROOT);
        if (!contentType.matches("video/[a-z0-9.+-]+")) {
            problems.add("contentType must look like video/mp4");
        }
        Long totalBytes = request.totalBytes();
        if (totalBytes == null || totalBytes <= 0 || totalBytes > maxVideoBytes) {
            problems.add("totalBytes must be between 1 and " + maxVideoBytes);
        }
        String fileSha = normalizeSha(request.fileSha256());
        if (fileSha == null) {
            problems.add("fileSha256 must be 64 hexadecimal characters");
        }
        if (!problems.isEmpty()) {
            throw new Failure(400, "VALIDATION_FAILED", String.join("; ", problems));
        }

        ChunkPlan plan = new ChunkPlan(totalBytes, chunkSize);
        UUID uploadId = UUID.randomUUID();
        String expiresAt = db.inTransaction(c -> {
            long channelId = requireChannel(c, channelHandle);
            return uploads.insertSession(c, uploadId, channelId, title, contentType, plan, fileSha, ttlMinutes);
        });
        return new Models.UploadCreated(uploadId, "UPLOADING", plan.totalBytes(), plan.chunkSize(),
                plan.totalChunks(), expiresAt, "/uploads/" + uploadId + "/chunks/{index}");
    }

    // ---- 2. Receive one chunk -----------------------------------------------------------

    Models.ChunkReceipt putChunk(String channelHandle, UUID uploadId, int index, String declaredSha, byte[] body)
            throws SQLException {
        String expectedSha = normalizeSha(declaredSha);
        if (expectedSha == null) {
            throw new Failure(400, "CHUNK_CHECKSUM_REQUIRED",
                    "send the chunk's SHA-256 as 64 hex characters in the X-Chunk-Sha256 header");
        }
        // Check integrity first and outside any transaction: a corrupted body should cost
        // us nothing in the database, and the client just re-sends this one chunk.
        String actualSha = sha256Hex(body);
        if (!actualSha.equals(expectedSha)) {
            throw new Failure(400, "CHUNK_CHECKSUM_MISMATCH",
                    "the bytes received do not match X-Chunk-Sha256; re-send this chunk",
                    Map.of("chunkIndex", index, "receivedSha256", actualSha));
        }

        return db.inTransaction(c -> {
            long channelId = requireChannel(c, channelHandle);
            Models.SessionRow session = owned(uploads.lockSessionShared(c, uploadId), channelId, uploadId);
            requireAcceptingChunks(session);

            ChunkPlan plan = session.plan();
            if (index < 0 || index >= plan.totalChunks()) {
                throw new Failure(400, "CHUNK_INDEX_OUT_OF_RANGE",
                        "chunk index must be between 0 and " + (plan.totalChunks() - 1));
            }
            int expectedSize = plan.expectedSize(index);
            if (body.length != expectedSize) {
                throw new Failure(400, "CHUNK_SIZE_MISMATCH",
                        "chunk " + index + " must be exactly " + expectedSize + " bytes, got " + body.length);
            }

            String result;
            if (uploads.insertChunkIfAbsent(c, uploadId, index, actualSha, body)) {
                result = "STORED";
            } else {
                String storedSha = uploads.findChunkSha(c, uploadId, index);
                if (!actualSha.equals(storedSha)) {
                    // Same index, different bytes: the client is confused (wrong file, wrong
                    // offset). Silently replacing a verified chunk could corrupt the video.
                    throw new Failure(409, "CHUNK_CONFLICT",
                            "chunk " + index + " was already stored with different bytes",
                            Map.of("chunkIndex", index, "storedSha256", storedSha));
                }
                result = "ALREADY_RECEIVED";
            }
            int received = uploads.receivedIndexes(c, uploadId).size();
            return new Models.ChunkReceipt(uploadId, index, result, received, plan.totalChunks());
        });
    }

    // ---- 3. Where am I? (used to resume) ------------------------------------------------

    Models.UploadProgress progress(String channelHandle, UUID uploadId) throws SQLException {
        return db.read(c -> {
            long channelId = requireChannel(c, channelHandle);
            Models.SessionRow s = owned(uploads.findSession(c, uploadId), channelId, uploadId);
            List<Integer> received = uploads.receivedIndexes(c, uploadId);
            long receivedBytes = uploads.receivedBytes(c, uploadId);
            Models.VideoRow video = "COMPLETED".equals(s.status()) ? videos.findByUploadId(c, uploadId) : null;
            return new Models.UploadProgress(uploadId, displayState(s), s.totalBytes(), s.chunkSize(),
                    s.totalChunks(), received.size(), receivedBytes,
                    ChunkPlan.missingRanges(s.totalChunks(), received), s.expiresAt(),
                    video == null ? null : video.id(), s.failureReason());
        });
    }

    // ---- 4. Finish and publish ----------------------------------------------------------

    /** What happened inside the transaction. A FAILED result is committed before we report it. */
    private record Completion(Models.VideoRow video, boolean alreadyCompleted, String failureReason) {}

    Models.CompleteResult complete(String channelHandle, UUID uploadId) throws SQLException {
        Completion outcome = db.inTransaction(c -> {
            long channelId = requireChannel(c, channelHandle);
            // FOR UPDATE: a second "complete" for this session waits here until the first commits,
            // then sees status COMPLETED and returns the same video instead of making another one.
            Models.SessionRow s = owned(uploads.lockSessionExclusive(c, uploadId), channelId, uploadId);

            if ("COMPLETED".equals(s.status())) {
                return new Completion(videos.findByUploadId(c, uploadId), true, null);
            }
            requireAcceptingChunks(s);

            List<Integer> received = uploads.receivedIndexes(c, uploadId);
            if (received.size() != s.totalChunks()) {
                List<String> missing = ChunkPlan.missingRanges(s.totalChunks(), received);
                throw new Failure(409, "CHUNKS_MISSING",
                        "upload is not complete yet; send the missing chunks first",
                        Map.of("missingChunks", missing));
            }

            // Every chunk matched its own checksum, but the client could still have sent the
            // right pieces of the wrong file, or put them at the wrong indexes. Hashing the
            // assembled bytes in index order is the only check that proves "this is the file
            // you promised".
            MessageDigest digest = newSha256();
            uploads.forEachChunk(c, uploadId, 0, s.totalChunks() - 1, (i, data) -> digest.update(data));
            String actual = HexFormat.of().formatHex(digest.digest());
            if (!actual.equals(s.fileSha256())) {
                String reason = "assembled file SHA-256 " + actual + " does not match declared " + s.fileSha256();
                uploads.markFailed(c, uploadId, reason);
                // Return instead of throwing, so the FAILED status commits and a retry sees it.
                return new Completion(null, false, reason);
            }

            Models.VideoRow video = videos.insertFromSession(c, UUID.randomUUID(), s);
            uploads.markCompleted(c, uploadId);
            return new Completion(video, false, null);
        });

        if (outcome.failureReason() != null) {
            throw new Failure(422, "FILE_CHECKSUM_MISMATCH", outcome.failureReason());
        }
        Models.VideoRow v = outcome.video();
        return new Models.CompleteResult(v.id(), uploadId, outcome.alreadyCompleted(), VideoService.view(v));
    }

    // ---- Shared rules -------------------------------------------------------------------

    private long requireChannel(Connection c, String handle) throws SQLException {
        if (handle == null || handle.isBlank()) {
            throw new Failure(401, "CHANNEL_REQUIRED", "send your channel handle in the X-Channel header");
        }
        Long id = uploads.findChannelId(c, handle.trim().toLowerCase(Locale.ROOT));
        if (id == null) {
            throw new Failure(401, "UNKNOWN_CHANNEL", "no channel with handle '" + handle.trim() + "'");
        }
        return id;
    }

    /**
     * Another channel's upload looks exactly like a missing one. Answering 403 would confirm
     * that the id exists, which leaks information for no benefit.
     */
    private static Models.SessionRow owned(Models.SessionRow s, long channelId, UUID uploadId) {
        if (s == null || s.channelId() != channelId) {
            throw new Failure(404, "UPLOAD_NOT_FOUND", "no upload " + uploadId + " for this channel");
        }
        return s;
    }

    private static void requireAcceptingChunks(Models.SessionRow s) {
        if ("FAILED".equals(s.status())) {
            throw new Failure(409, "UPLOAD_FAILED", "this upload failed and must be restarted: " + s.failureReason());
        }
        if ("COMPLETED".equals(s.status())) {
            throw new Failure(409, "UPLOAD_ALREADY_COMPLETED", "this upload is already published");
        }
        // Expiry is checked lazily, with PostgreSQL's clock, instead of by a background job.
        if (s.expired()) {
            throw new Failure(410, "UPLOAD_EXPIRED", "this upload expired at " + s.expiresAt() + "; start a new one");
        }
    }

    private static String displayState(Models.SessionRow s) {
        if ("UPLOADING".equals(s.status()) && s.expired()) {
            return "EXPIRED";
        }
        return s.status();
    }

    static String normalizeSha(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        return v.matches("[0-9a-f]{64}") ? v : null;
    }

    static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(newSha256().digest(data));
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            // Every Java runtime is required to ship SHA-256.
            throw new IllegalStateException(impossible);
        }
    }
}
```

**Main methods explained:**
- `create` collects **all** validation problems into one message, so a client fixes everything in one round trip. The `ChunkPlan` is built from the server's chunk size, not from the client.
- `putChunk` order: header format → hash → (transaction) channel → shared lock + ownership → status/expiry → index → size → insert-or-compare → count. Cheap checks first; the database last.
- `progress` is a read without locks; it can be slightly behind a chunk that is committing at that very moment, which is harmless.
- `complete` is the critical section. The private record `Completion` carries the outcome out of the lambda, because a lambda cannot both commit and throw.
- `requireAcceptingChunks` is shared by `putChunk` and `complete`, so both have exactly the same idea of "still open".

---

### `VideoService.java`

- **Importance:** proves that what was uploaded can be watched, byte for byte, including ranges.
- **Purpose:** `get` (metadata), `prepare` (decide the range, check the chunks exist) and `stream` (write the exact bytes).
- **Connections:** called by `Api`; uses `ByteRange`, `ChunkPlan`, both repositories and `Db`.
- **What to notice:** `prepare` runs **before** headers are sent, so a problem becomes a clean error instead of a cut-off body. `writeSlice` copies only the part of each chunk that falls inside the range.

**File: `src/main/java/learning/youtube/VideoService.java`**

```java
package learning.youtube;

import java.io.IOException;
import java.io.OutputStream;
import java.sql.SQLException;
import java.util.UUID;

/**
 * The "watch" side: video metadata and byte-range playback.
 * Playback is split in two steps so Api.java can send correct headers before any bytes:
 *   prepare(...) checks the video, the Range header and that every needed chunk exists;
 *   stream(...)  then writes exactly those bytes.
 */
final class VideoService {

    /** Everything Api.java needs to answer a playback request. */
    record Playback(Models.VideoRow video, ByteRange.Kind kind, ByteRange range) {}

    private final Db db;
    private final UploadRepository uploads;
    private final VideoRepository videos;

    VideoService(Db db, UploadRepository uploads, VideoRepository videos) {
        this.db = db;
        this.uploads = uploads;
        this.videos = videos;
    }

    Models.VideoView get(UUID id) throws SQLException {
        return view(require(db.read(c -> videos.findById(c, id)), id));
    }

    Playback prepare(UUID id, String rangeHeader) throws SQLException {
        Models.VideoRow video = require(db.read(c -> videos.findById(c, id)), id);
        ByteRange.Decision decision = ByteRange.decide(rangeHeader, video.sizeBytes());
        if (decision.kind() == ByteRange.Kind.UNSATISFIABLE) {
            return new Playback(video, decision.kind(), null);
        }
        ByteRange range = decision.range();
        ChunkPlan plan = new ChunkPlan(video.sizeBytes(), video.chunkSize());
        int first = plan.chunkOf(range.start());
        int last = plan.chunkOf(range.end());
        int present = db.read(c -> uploads.countChunksBetween(c, video.uploadId(), first, last));
        // Should never happen (chunks of a published video cannot be deleted), but if it did we
        // would rather fail now with a clear 500 than send headers and then a truncated body.
        if (present != last - first + 1) {
            throw new IllegalStateException("video " + id + " is missing stored chunks " + first + ".." + last);
        }
        return new Playback(video, decision.kind(), range);
    }

    /**
     * Writes bytes range.start..range.end. Only the chunks that overlap the range are read,
     * so seeking to minute 40 of a long video does not read minutes 1 to 39.
     */
    void stream(Playback playback, OutputStream out) throws SQLException {
        Models.VideoRow v = playback.video();
        ByteRange range = playback.range();
        ChunkPlan plan = new ChunkPlan(v.sizeBytes(), v.chunkSize());
        int first = plan.chunkOf(range.start());
        int last = plan.chunkOf(range.end());
        // inTransaction only so the driver streams rows instead of loading them all (see forEachChunk).
        db.inTransaction(c -> {
            uploads.forEachChunk(c, v.uploadId(), first, last, (index, data) -> writeSlice(out, plan, range, index, data));
            return null;
        });
    }

    private static void writeSlice(OutputStream out, ChunkPlan plan, ByteRange range, int index, byte[] data)
            throws IOException {
        long chunkStart = (long) index * plan.chunkSize();
        long chunkEnd = chunkStart + data.length - 1;
        long from = Math.max(range.start(), chunkStart);
        long to = Math.min(range.end(), chunkEnd);
        out.write(data, (int) (from - chunkStart), (int) (to - from + 1));
    }

    private static Models.VideoRow require(Models.VideoRow video, UUID id) {
        if (video == null) {
            throw new Failure(404, "VIDEO_NOT_FOUND", "no video " + id);
        }
        return video;
    }

    static Models.VideoView view(Models.VideoRow v) {
        return new Models.VideoView(v.id(), v.channelHandle(), v.title(), v.contentType(), v.sizeBytes(),
                v.sha256(), v.publishedAt(), "/videos/" + v.id() + "/content");
    }
}
```

---

### `Api.java`

- **Importance:** the only door into the system. All HTTP details (paths, methods, status codes, headers, body limits, JSON) are here, so the services never see HTTP.
- **Purpose:** starts the JDK `HttpServer` with 16 threads, routes the 7 endpoints, reads bodies with limits, writes JSON, maps `Failure` / `SQLException` to responses, and implements range responses.
- **Connections:** receives `UploadService`, `VideoService` and `Db` from `Main`; uses `Models` and `Failure`.
- **What to notice:** `readBody` reads `limit + 1` bytes to detect oversize without trusting `Content-Length`; `201` vs `200` tells "new" from "retry"; SQLState class `08` → `503`; the order of `else if` matters (`/complete` and `/chunks/…` are checked before the generic `/uploads/{id}`).

**File: `src/main/java/learning/youtube/Api.java`**

```java
package learning.youtube;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The HTTP layer. It turns requests into service calls and results or Failures into responses.
 * No business rules live here; the only checks are "is this well-formed HTTP?" (path, JSON,
 * body size). We use the JDK's built-in HTTP server to keep the project free of a framework,
 * so every routing and header decision is visible in this one file.
 */
final class Api {

    private static final Pattern UPLOAD = Pattern.compile("^/uploads/([^/]+)$");
    private static final Pattern CHUNK = Pattern.compile("^/uploads/([^/]+)/chunks/([^/]+)$");
    private static final Pattern COMPLETE = Pattern.compile("^/uploads/([^/]+)/complete$");
    private static final Pattern VIDEO = Pattern.compile("^/videos/([^/]+)$");
    private static final Pattern CONTENT = Pattern.compile("^/videos/([^/]+)/content$");

    private static final int MAX_JSON_BYTES = 16 * 1024;

    private final UploadService uploads;
    private final VideoService videos;
    private final Db db;
    private final ObjectMapper json = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private HttpServer server;
    private ExecutorService threads;

    Api(UploadService uploads, VideoService videos, Db db) {
        this.uploads = uploads;
        this.videos = videos;
        this.db = db;
    }

    void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        // A fixed pool caps concurrent requests, and therefore memory: each chunk upload
        // holds at most one chunk body (8 MiB worst case) in memory.
        threads = Executors.newFixedThreadPool(16);
        server.setExecutor(threads);
        server.createContext("/", this::handle);
        server.start();
    }

    void stop() {
        if (server != null) {
            server.stop(2);
            threads.shutdown();
        }
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            try {
                route(ex);
            } catch (Failure f) {
                sendError(ex, f.status, f.code, f.getMessage(), f.details);
            } catch (SQLException e) {
                if (isConnectionProblem(e)) {
                    sendError(ex, 503, "DATABASE_UNAVAILABLE", "the database is not reachable; try again shortly", Map.of());
                } else {
                    e.printStackTrace();
                    sendError(ex, 500, "INTERNAL_ERROR", "unexpected database error", Map.of());
                }
            } catch (UncheckedIOException clientWentAway) {
                // The viewer closed the player mid-download. Nothing to answer; just stop.
            } catch (RuntimeException e) {
                e.printStackTrace();
                sendError(ex, 500, "INTERNAL_ERROR", "unexpected error", Map.of());
            }
        }
    }

    private void route(HttpExchange ex) throws IOException, SQLException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        String channel = ex.getRequestHeaders().getFirst("X-Channel");
        Matcher m;

        if (path.equals("/health")) {
            requireMethod(method, "GET");
            sendHealth(ex);
        } else if (path.equals("/uploads")) {
            requireMethod(method, "POST");
            Models.CreateUploadRequest request = readJson(ex, Models.CreateUploadRequest.class);
            Models.UploadCreated created = uploads.create(channel, request);
            ex.getResponseHeaders().set("Location", "/uploads/" + created.uploadId());
            sendJson(ex, 201, created);
        } else if ((m = CHUNK.matcher(path)).matches()) {
            requireMethod(method, "PUT");
            UUID id = parseId(m.group(1));
            int index = parseIndex(m.group(2));
            byte[] body = readBody(ex, UploadService.MAX_CHUNK_SIZE, "CHUNK_TOO_LARGE");
            String sha = ex.getRequestHeaders().getFirst("X-Chunk-Sha256");
            Models.ChunkReceipt receipt = uploads.putChunk(channel, id, index, sha, body);
            // 201 the first time, 200 for a retry, so the client can tell them apart if it cares.
            sendJson(ex, "STORED".equals(receipt.result()) ? 201 : 200, receipt);
        } else if ((m = COMPLETE.matcher(path)).matches()) {
            requireMethod(method, "POST");
            Models.CompleteResult result = uploads.complete(channel, parseId(m.group(1)));
            sendJson(ex, result.alreadyCompleted() ? 200 : 201, result);
        } else if ((m = UPLOAD.matcher(path)).matches()) {
            requireMethod(method, "GET");
            sendJson(ex, 200, uploads.progress(channel, parseId(m.group(1))));
        } else if ((m = CONTENT.matcher(path)).matches()) {
            requireMethod(method, "GET");
            sendContent(ex, parseId(m.group(1)));
        } else if ((m = VIDEO.matcher(path)).matches()) {
            requireMethod(method, "GET");
            sendJson(ex, 200, videos.get(parseId(m.group(1))));
        } else {
            throw new Failure(404, "NOT_FOUND", "no route for " + path);
        }
    }

    // ---- Playback -----------------------------------------------------------------------

    private void sendContent(HttpExchange ex, UUID id) throws IOException, SQLException {
        VideoService.Playback playback = videos.prepare(id, ex.getRequestHeaders().getFirst("Range"));
        long size = playback.video().sizeBytes();
        var headers = ex.getResponseHeaders();
        headers.set("Accept-Ranges", "bytes");

        if (playback.kind() == ByteRange.Kind.UNSATISFIABLE) {
            headers.set("Content-Range", "bytes */" + size);
            sendError(ex, 416, "RANGE_NOT_SATISFIABLE", "the video is " + size + " bytes long", Map.of());
            return;
        }
        ByteRange range = playback.range();
        headers.set("Content-Type", playback.video().contentType());
        int status = 200;
        if (playback.kind() == ByteRange.Kind.PARTIAL) {
            status = 206;
            headers.set("Content-Range", "bytes " + range.start() + "-" + range.end() + "/" + size);
        }
        ex.sendResponseHeaders(status, range.length());
        try (OutputStream out = ex.getResponseBody()) {
            videos.stream(playback, out);
        }
    }

    // ---- Helpers ------------------------------------------------------------------------

    private void sendHealth(HttpExchange ex) throws IOException {
        try {
            db.read(c -> c.createStatement().execute("SELECT 1"));
            sendJson(ex, 200, new Models.Health("UP", "UP"));
        } catch (SQLException e) {
            sendJson(ex, 503, new Models.Health("DEGRADED", "DOWN"));
        }
    }

    private static void requireMethod(String actual, String expected) {
        if (!actual.equals(expected)) {
            throw new Failure(405, "METHOD_NOT_ALLOWED", "use " + expected + " for this path");
        }
    }

    private static UUID parseId(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new Failure(400, "INVALID_ID", "'" + raw + "' is not a valid id");
        }
    }

    private static int parseIndex(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new Failure(400, "INVALID_CHUNK_INDEX", "chunk index must be a whole number");
        }
    }

    /** Reads at most limit bytes. One byte more means the body is too big. */
    private static byte[] readBody(HttpExchange ex, int limit, String tooLargeCode) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] body = in.readNBytes(limit + 1);
            if (body.length > limit) {
                throw new Failure(413, tooLargeCode, "request body is larger than " + limit + " bytes");
            }
            return body;
        }
    }

    private <T> T readJson(HttpExchange ex, Class<T> type) throws IOException {
        byte[] body = readBody(ex, MAX_JSON_BYTES, "BODY_TOO_LARGE");
        try {
            return json.readValue(body, type);
        } catch (JsonProcessingException e) {
            throw new Failure(400, "INVALID_JSON", "request body must be a JSON object with the documented fields");
        }
    }

    private void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendError(HttpExchange ex, int status, String code, String message, Map<String, Object> details)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        body.putAll(details);
        sendJson(ex, status, body);
    }

    /** SQLState class 08 means "could not talk to the database", which is worth a retry (503). */
    private static boolean isConnectionProblem(SQLException e) {
        String state = e.getSQLState();
        return state != null && state.startsWith("08");
    }
}
```

**Explained:** `try (ex)` uses Java's try-with-resources on the `HttpExchange` (it is `AutoCloseable`), so every exchange is closed even after an error. `JsonInclude.Include.NON_NULL` leaves out `null` fields such as `videoId` while still uploading. `server.createContext("/", this::handle)` sends every path to one method; the method reference `this::handle` is shorthand for a lambda.

---

### `ChunkPlanTest.java` and `ByteRangeTest.java`

- **Importance:** the arithmetic and parsing that everything depends on, checked on every Docker build.
- **Purpose:** unit tests with no database.
- **Connections:** run by Maven during `mvn package` inside the Dockerfile.
- **What to notice:** the edge cases: exact multiple, 1-byte file, out-of-range index, suffix ranges, and "start past end" (the bug that `startingPastTheEndIsUnsatisfiable` caught).

**File: `src/test/java/learning/youtube/ChunkPlanTest.java`**

```java
package learning.youtube;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Pure arithmetic, so these run during the Docker build without a database. */
class ChunkPlanTest {

    @Test
    void lastChunkHoldsTheRemainder() {
        ChunkPlan plan = new ChunkPlan(600_000, 262_144);
        assertEquals(3, plan.totalChunks());
        assertEquals(262_144, plan.expectedSize(0));
        assertEquals(262_144, plan.expectedSize(1));
        assertEquals(75_712, plan.expectedSize(2));
    }

    @Test
    void exactMultipleHasNoTinyExtraChunk() {
        ChunkPlan plan = new ChunkPlan(524_288, 262_144);
        assertEquals(2, plan.totalChunks());
        assertEquals(262_144, plan.expectedSize(1));
    }

    @Test
    void oneByteFileIsOneChunk() {
        ChunkPlan plan = new ChunkPlan(1, 262_144);
        assertEquals(1, plan.totalChunks());
        assertEquals(1, plan.expectedSize(0));
    }

    @Test
    void indexOutsideThePlanIsRejected() {
        ChunkPlan plan = new ChunkPlan(600_000, 262_144);
        assertThrows(IllegalArgumentException.class, () -> plan.expectedSize(3));
        assertThrows(IllegalArgumentException.class, () -> plan.expectedSize(-1));
    }

    @Test
    void byteOffsetsMapToTheirChunk() {
        ChunkPlan plan = new ChunkPlan(600_000, 262_144);
        assertEquals(0, plan.chunkOf(0));
        assertEquals(0, plan.chunkOf(262_143));
        assertEquals(1, plan.chunkOf(262_144));
        assertEquals(2, plan.chunkOf(599_999));
    }

    @Test
    void missingRangesAreCompact() {
        assertEquals(List.of("0-6"), ChunkPlan.missingRanges(7, List.of()));
        assertEquals(List.of("2-3", "5-6"), ChunkPlan.missingRanges(7, List.of(0, 1, 4)));
        assertEquals(List.of("1"), ChunkPlan.missingRanges(3, List.of(0, 2)));
        assertEquals(List.of(), ChunkPlan.missingRanges(3, List.of(0, 1, 2)));
    }
}
```

**File: `src/test/java/learning/youtube/ByteRangeTest.java`**

```java
package learning.youtube;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ByteRangeTest {

    private static final long SIZE = 1000;

    private static ByteRange.Decision decide(String header) {
        return ByteRange.decide(header, SIZE);
    }

    @Test
    void noHeaderMeansWholeFile() {
        ByteRange.Decision d = decide(null);
        assertEquals(ByteRange.Kind.FULL, d.kind());
        assertEquals(new ByteRange(0, 999), d.range());
    }

    @Test
    void closedRange() {
        ByteRange.Decision d = decide("bytes=100-199");
        assertEquals(ByteRange.Kind.PARTIAL, d.kind());
        assertEquals(100, d.range().length());
    }

    @Test
    void openEndedAndOversizedRangesAreTrimmed() {
        assertEquals(new ByteRange(900, 999), decide("bytes=900-").range());
        assertEquals(new ByteRange(900, 999), decide("bytes=900-5000").range());
    }

    @Test
    void suffixRangeMeansLastBytes() {
        assertEquals(new ByteRange(800, 999), decide("bytes=-200").range());
        assertEquals(new ByteRange(0, 999), decide("bytes=-5000").range());
    }

    @Test
    void startingPastTheEndIsUnsatisfiable() {
        assertEquals(ByteRange.Kind.UNSATISFIABLE, decide("bytes=1000-").kind());
        assertEquals(ByteRange.Kind.UNSATISFIABLE, decide("bytes=-0").kind());
    }

    @Test
    void headersWeDoNotSupportFallBackToTheWholeFile() {
        assertEquals(ByteRange.Kind.FULL, decide("bytes=0-10,20-30").kind());
        assertEquals(ByteRange.Kind.FULL, decide("items=0-10").kind());
        assertEquals(ByteRange.Kind.FULL, decide("bytes=abc-").kind());
        assertEquals(ByteRange.Kind.FULL, decide("bytes=50-10").kind());
    }
}
```

---

### `UploadIntegrationTest.java`

- **Importance:** the proof that the unique feature holds against a **real** PostgreSQL, including the races.
- **Purpose:** 13 scenarios: out-of-order upload + playback, resume ranges, identical retry, conflict, corruption, wrong size, early complete, 8 simultaneous completes, 6 simultaneous identical chunks, wrong file hash (and that the failure is remembered), expiry, ownership, late chunk after completion.
- **Connections:** builds real `Db`, repositories and services (no HTTP); needs the Compose database.
- **What to notice:** `race(n, task)` uses a `CountDownLatch` so all threads start at the same instant; `@EnabledIfEnvironmentVariable` skips the class when `TEST_DB_URL` is not set, so the Docker build does not need a database. The chunk size is 1 KiB so tests are fast.

**File: `src/test/java/learning/youtube/UploadIntegrationTest.java`**

```java
package learning.youtube;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Runs the real services against a real PostgreSQL that already has db/schema.sql applied.
 * Skipped unless TEST_DB_URL is set, which is why the Docker build (no database) skips it:
 *   TEST_DB_URL=jdbc:postgresql://localhost:5433/youtube mvn test
 * WARNING: it deletes uploads and videos. Use the throw-away Compose database only.
 */
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class UploadIntegrationTest {

    private static final int CHUNK = 1024;          // small chunks keep the test fast
    private static final String ASHA = "cooking_with_asha";
    private static final String RAVI = "travel_ravi";

    private Db db;
    private UploadService uploads;
    private VideoService videos;

    @BeforeEach
    void setUp() throws SQLException {
        db = new Db(System.getenv("TEST_DB_URL"),
                System.getenv().getOrDefault("TEST_DB_USER", "youtube"),
                System.getenv().getOrDefault("TEST_DB_PASSWORD", "learning-only"));
        db.inTransaction(c -> {
            c.createStatement().execute("TRUNCATE videos, upload_chunks, upload_sessions");
            return null;
        });
        UploadRepository ur = new UploadRepository();
        VideoRepository vr = new VideoRepository();
        uploads = new UploadService(db, ur, vr, CHUNK, 10_000_000, 60);
        videos = new VideoService(db, ur, vr);
    }

    // ---- helpers ----

    private static byte[] file(int size) {
        byte[] data = new byte[size];
        new Random(42).nextBytes(data);
        return data;
    }

    private static byte[] chunk(byte[] file, int index) {
        int from = index * CHUNK;
        return Arrays.copyOfRange(file, from, Math.min(file.length, from + CHUNK));
    }

    private Models.UploadCreated start(byte[] file) throws SQLException {
        return uploads.create(ASHA, new Models.CreateUploadRequest("Masala dosa at home", "video/mp4",
                (long) file.length, UploadService.sha256Hex(file)));
    }

    private Models.ChunkReceipt send(UUID id, byte[] file, int index) throws SQLException {
        byte[] part = chunk(file, index);
        return uploads.putChunk(ASHA, id, index, UploadService.sha256Hex(part), part);
    }

    private byte[] play(UUID videoId, String range) throws SQLException {
        VideoService.Playback p = videos.prepare(videoId, range);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        videos.stream(p, out);
        return out.toByteArray();
    }

    private int count(String sql, UUID id) throws SQLException {
        return db.read(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
    }

    // ---- the core flow ----

    @Test
    void outOfOrderChunksCompleteIntoOnePlayableVideo() throws Exception {
        byte[] f = file(2500);                       // 1024 + 1024 + 452
        Models.UploadCreated u = start(f);
        assertEquals(3, u.totalChunks());

        send(u.uploadId(), f, 2);
        send(u.uploadId(), f, 0);
        send(u.uploadId(), f, 1);

        Models.CompleteResult done = uploads.complete(ASHA, u.uploadId());
        assertFalse(done.alreadyCompleted());
        assertArrayEquals(f, play(done.videoId(), null));
        // A range that crosses the 0/1 chunk boundary.
        assertArrayEquals(Arrays.copyOfRange(f, 1000, 1100), play(done.videoId(), "bytes=1000-1099"));
        assertArrayEquals(Arrays.copyOfRange(f, 2400, 2500), play(done.videoId(), "bytes=-100"));
    }

    // ---- the unique feature: resumable, retry-safe, publish-once ----

    @Test
    void progressListsExactlyTheMissingChunksForResume() throws Exception {
        byte[] f = file(7 * CHUNK);
        Models.UploadCreated u = start(f);
        send(u.uploadId(), f, 0);
        send(u.uploadId(), f, 1);
        send(u.uploadId(), f, 4);

        Models.UploadProgress p = uploads.progress(ASHA, u.uploadId());
        assertEquals("UPLOADING", p.state());
        assertEquals(3, p.receivedChunks());
        assertEquals(List.of("2-3", "5-6"), p.missingChunks());
    }

    @Test
    void identicalRetryIsAcknowledgedAndStoredOnce() throws Exception {
        byte[] f = file(2000);
        Models.UploadCreated u = start(f);
        assertEquals("STORED", send(u.uploadId(), f, 0).result());
        Models.ChunkReceipt again = send(u.uploadId(), f, 0);
        assertEquals("ALREADY_RECEIVED", again.result());
        assertEquals(1, again.receivedChunks());
        assertEquals(1, count("SELECT count(*) FROM upload_chunks WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void differentBytesForAStoredIndexAreAConflict() throws Exception {
        byte[] f = file(2000);
        Models.UploadCreated u = start(f);
        send(u.uploadId(), f, 0);
        byte[] other = file(3000);
        byte[] wrong = Arrays.copyOfRange(other, 1500, 1500 + CHUNK);
        Failure e = assertThrows(Failure.class,
                () -> uploads.putChunk(ASHA, u.uploadId(), 0, UploadService.sha256Hex(wrong), wrong));
        assertEquals("CHUNK_CONFLICT", e.code);
    }

    @Test
    void corruptedChunkIsRejectedBeforeStorage() throws Exception {
        byte[] f = file(2000);
        Models.UploadCreated u = start(f);
        byte[] part = chunk(f, 0);
        String sha = UploadService.sha256Hex(part);
        part[10] ^= 1;                               // one flipped bit "in transit"
        Failure e = assertThrows(Failure.class, () -> uploads.putChunk(ASHA, u.uploadId(), 0, sha, part));
        assertEquals("CHUNK_CHECKSUM_MISMATCH", e.code);
        assertEquals(0, count("SELECT count(*) FROM upload_chunks WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void wrongSizedChunkIsRejected() throws Exception {
        byte[] f = file(2000);
        Models.UploadCreated u = start(f);
        byte[] shortPart = Arrays.copyOfRange(f, 0, 500);
        Failure e = assertThrows(Failure.class,
                () -> uploads.putChunk(ASHA, u.uploadId(), 0, UploadService.sha256Hex(shortPart), shortPart));
        assertEquals("CHUNK_SIZE_MISMATCH", e.code);
    }

    @Test
    void completingEarlyReportsWhatIsMissing() throws Exception {
        byte[] f = file(3 * CHUNK);
        Models.UploadCreated u = start(f);
        send(u.uploadId(), f, 1);
        Failure e = assertThrows(Failure.class, () -> uploads.complete(ASHA, u.uploadId()));
        assertEquals("CHUNKS_MISSING", e.code);
        assertEquals(List.of("0", "2"), e.details.get("missingChunks"));
    }

    @Test
    void manySimultaneousCompletesPublishExactlyOneVideo() throws Exception {
        byte[] f = file(5 * CHUNK + 7);
        Models.UploadCreated u = start(f);
        for (int i = 0; i < u.totalChunks(); i++) {
            send(u.uploadId(), f, i);
        }
        List<Models.CompleteResult> results = race(8, () -> uploads.complete(ASHA, u.uploadId()));

        Set<UUID> ids = new HashSet<>();
        int fresh = 0;
        for (Models.CompleteResult r : results) {
            ids.add(r.videoId());
            if (!r.alreadyCompleted()) {
                fresh++;
            }
        }
        assertEquals(1, ids.size(), "every caller must see the same video");
        assertEquals(1, fresh, "exactly one caller actually published");
        assertEquals(1, count("SELECT count(*) FROM videos WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void simultaneousIdenticalChunkRetriesStoreOneRow() throws Exception {
        byte[] f = file(2 * CHUNK);
        Models.UploadCreated u = start(f);
        List<Models.ChunkReceipt> results = race(6, () -> send(u.uploadId(), f, 1));
        long stored = results.stream().filter(r -> r.result().equals("STORED")).count();
        assertEquals(1, stored);
        assertEquals(1, count("SELECT count(*) FROM upload_chunks WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void wrongWholeFileChecksumFailsAndTheFailureIsRemembered() throws Exception {
        byte[] f = file(2 * CHUNK);
        Models.UploadCreated u = uploads.create(ASHA, new Models.CreateUploadRequest("Oops", "video/mp4",
                (long) f.length, UploadService.sha256Hex(file(10))));   // declared hash of some other file
        send(u.uploadId(), f, 0);
        send(u.uploadId(), f, 1);
        Failure e = assertThrows(Failure.class, () -> uploads.complete(ASHA, u.uploadId()));
        assertEquals("FILE_CHECKSUM_MISMATCH", e.code);

        // The FAILED state was committed, so a retry does not try again or publish anything.
        assertEquals("FAILED", uploads.progress(ASHA, u.uploadId()).state());
        Failure again = assertThrows(Failure.class, () -> uploads.complete(ASHA, u.uploadId()));
        assertEquals("UPLOAD_FAILED", again.code);
        assertEquals(0, count("SELECT count(*) FROM videos WHERE upload_id = ?", u.uploadId()));
    }

    @Test
    void expiredSessionRefusesChunks() throws Exception {
        byte[] f = file(2 * CHUNK);
        Models.UploadCreated u = start(f);
        db.inTransaction(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE upload_sessions SET created_at = now() - interval '2 days', "
                            + "expires_at = now() - interval '1 minute' WHERE id = ?")) {
                ps.setObject(1, u.uploadId());
                ps.executeUpdate();
            }
            return null;
        });
        assertEquals("EXPIRED", uploads.progress(ASHA, u.uploadId()).state());
        Failure e = assertThrows(Failure.class, () -> send(u.uploadId(), f, 0));
        assertEquals("UPLOAD_EXPIRED", e.code);
        assertEquals(410, e.status);
    }

    @Test
    void anotherChannelCannotSeeOrWriteTheUpload() throws Exception {
        byte[] f = file(2 * CHUNK);
        Models.UploadCreated u = start(f);
        byte[] part = chunk(f, 0);
        Failure e = assertThrows(Failure.class,
                () -> uploads.putChunk(RAVI, u.uploadId(), 0, UploadService.sha256Hex(part), part));
        assertEquals(404, e.status);
        assertEquals("UPLOAD_NOT_FOUND", e.code);
    }

    @Test
    void completedUploadRefusesLateChunksAndRepeatCompleteIsHarmless() throws Exception {
        byte[] f = file(CHUNK);
        Models.UploadCreated u = start(f);
        send(u.uploadId(), f, 0);
        Models.CompleteResult first = uploads.complete(ASHA, u.uploadId());
        Models.CompleteResult second = uploads.complete(ASHA, u.uploadId());
        assertTrue(second.alreadyCompleted());
        assertEquals(first.videoId(), second.videoId());
        Failure e = assertThrows(Failure.class, () -> send(u.uploadId(), f, 0));
        assertEquals("UPLOAD_ALREADY_COMPLETED", e.code);
        assertNull(uploads.progress(ASHA, u.uploadId()).failureReason());
    }

    /** Starts n copies of the task at the same instant and collects their results. */
    private static <T> List<T> race(int n, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                go.await();
                return task.call();
            }));
        }
        go.countDown();
        List<T> results = new ArrayList<>();
        for (Future<T> f : futures) {
            results.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();
        return results;
    }
}
```

**Explained:** `@BeforeEach` runs before every `@Test` method and empties the upload tables, so tests do not affect each other. `assertThrows` runs a lambda and returns the exception, so the test can check its `code`.

---

## Part 13 — Run, verify and explore

> **What was actually verified.** The Java code was compiled and all 25 tests (12 unit + 13 integration) passed three times in a row against a real PostgreSQL 16. Every command in steps 4–18 below was run against the running server, and the outputs shown are from that run. Your ids and hashes **will differ** because `sample.mp4` is random bytes.
> The `docker compose build` itself could not be run in the environment where this guide was produced (Docker Hub and Maven Central were blocked there), so the first build on your machine is the first real run of the Dockerfile. It uses standard images and plugins; if it fails, see the fixes at the end of this part.

**Shell:** macOS/Linux terminal, or **Git Bash / WSL on Windows** (PowerShell's `curl` is a different program). You need Docker Desktop (or Docker Engine with Compose v2) and `curl`.

### Step 1 — Prepare

```bash
git clone https://github.com/KVLMadhav/youtubeSD.git
cd youtubeSD                     # the project folder from Part 12
docker --version                 # any recent version with "docker compose"

# A test "video": 600,000 random bytes. The server never decodes video,
# so random bytes are fine and give a short last chunk.
head -c 600000 /dev/urandom > sample.mp4

# Works with Linux/Git Bash (sha256sum) and macOS (shasum).
sha() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

SIZE=$(wc -c < sample.mp4 | tr -d ' ')
FILE_SHA=$(sha sample.mp4)
CHUNK=262144                     # must match CHUNK_SIZE_BYTES in compose.yaml
N=$(( (SIZE + CHUNK - 1) / CHUNK ))
for ((i=0; i<N; i++)); do dd if=sample.mp4 of=chunk-$i bs=$CHUNK skip=$i count=1 2>/dev/null; done
echo "SIZE=$SIZE N=$N"; ls -l chunk-*

B=http://localhost:8080
PSQL="docker compose exec -T db psql -U youtube -d youtube"
```
**Expect:** `SIZE=600000 N=3`, two files of 262,144 bytes and one of 75,712. (Want to use a real video? Put it at `sample.mp4`; everything above adapts, as long as it is ≤ 50 MiB.)

### Step 2 — Build and start

```bash
docker compose up --build -d
```
**What it does:** builds the app image (compiles, runs the 12 unit tests, packages the jar), starts PostgreSQL, loads `db/schema.sql` into the empty volume, waits for the health check, and starts the app.
**Expect:** the first build takes a few minutes (it downloads Maven dependencies); it ends with both containers `Started`.

### Step 3 — Check that both are running

```bash
docker compose ps
docker compose logs app
```
**Expect:** `db` shows `healthy`; `app` shows `Up`. The log contains:
```
YouTube upload service listening on port 8080 (chunk size 262144 bytes)
```

### Step 4 — A normal successful request: health

```bash
curl -s -w "\n" $B/health
```
```json
{"status":"UP","database":"UP"}
```

### Step 5 — Start a Resumable Upload Session (F1)

```bash
CREATED=$(curl -s -X POST $B/uploads \
  -H "X-Channel: cooking_with_asha" -H "Content-Type: application/json" \
  -d "{\"title\":\"Masala dosa at home\",\"contentType\":\"video/mp4\",\"totalBytes\":$SIZE,\"fileSha256\":\"$FILE_SHA\"}")
echo "$CREATED"
UPLOAD=$(echo "$CREATED" | sed -E 's/.*"uploadId":"([^"]+)".*/\1/')
echo "UPLOAD=$UPLOAD"
```
```json
{"uploadId":"da93639d-4225-48e3-bce7-4a827f25d6df","status":"UPLOADING","totalBytes":600000,"chunkSize":262144,"totalChunks":3,"expiresAt":"2026-12-21T04:47:39.578934Z","chunkUrlTemplate":"/uploads/da93639d-4225-48e3-bce7-4a827f25d6df/chunks/{index}"}
```
The server chose the chunk size and told you there are 3 chunks.

### Step 6 — Upload out of order, "lose" a chunk, ask what is missing (F5)

```bash
put() {  # put <index> <file> [sha-to-send-instead]
  curl -s -w "  -> HTTP %{http_code}\n" -X PUT $B/uploads/$UPLOAD/chunks/$1 \
    -H "X-Channel: cooking_with_asha" -H "X-Chunk-Sha256: ${3:-$(sha $2)}" --data-binary @$2
}
put 0 chunk-0
put 2 chunk-2                       # pretend chunk 1 was lost in a tunnel
curl -s -w "  -> HTTP %{http_code}\n" $B/uploads/$UPLOAD -H "X-Channel: cooking_with_asha"
curl -s -w "  -> HTTP %{http_code}\n" -X POST $B/uploads/$UPLOAD/complete -H "X-Channel: cooking_with_asha"
```
```
{"uploadId":"da93…","chunkIndex":0,"result":"STORED","receivedChunks":1,"totalChunks":3}  -> HTTP 201
{"uploadId":"da93…","chunkIndex":2,"result":"STORED","receivedChunks":2,"totalChunks":3}  -> HTTP 201
{"uploadId":"da93…","state":"UPLOADING",…,"receivedChunks":2,"receivedBytes":337856,"missingChunks":["1"],…}  -> HTTP 200
{"error":"CHUNKS_MISSING","message":"upload is not complete yet; send the missing chunks first","missingChunks":["1"]}  -> HTTP 409
```
**This is resume:** the client learns it only needs chunk 1, and complete refuses to publish an incomplete file.

### Step 7 — Resume: send only the missing chunk

```bash
put 1 chunk-1
```
```
{"uploadId":"da93…","chunkIndex":1,"result":"STORED","receivedChunks":3,"totalChunks":3}  -> HTTP 201
```

### Step 8 — A retry and a conflict (F4)

```bash
put 1 chunk-1       # same bytes again: the "response was lost" retry
put 0 chunk-1       # a buggy client sends chunk 1's bytes as chunk 0
```
```
{"uploadId":"da93…","chunkIndex":1,"result":"ALREADY_RECEIVED","receivedChunks":3,"totalChunks":3}  -> HTTP 200
{"error":"CHUNK_CONFLICT","message":"chunk 0 was already stored with different bytes","chunkIndex":0,"storedSha256":"3e5c…e6be"}  -> HTTP 409
```

### Step 9 — Damaged bytes (F2)

```bash
put 1 chunk-1 "$(sha chunk-0)"      # header does not match the body
```
```
{"error":"CHUNK_CHECKSUM_MISMATCH","message":"the bytes received do not match X-Chunk-Sha256; re-send this chunk","chunkIndex":1,"receivedSha256":"d5e7…163e"}  -> HTTP 400
```

### Step 10 — Breaking the chunk plan (F3)

```bash
put 3 chunk-2       # there is no chunk 3
put 0 chunk-2       # chunk 0 must be full-sized
```
```
{"error":"CHUNK_INDEX_OUT_OF_RANGE","message":"chunk index must be between 0 and 2"}  -> HTTP 400
{"error":"CHUNK_SIZE_MISMATCH","message":"chunk 0 must be exactly 262144 bytes, got 75712"}  -> HTTP 400
```

### Step 11 — Complete and publish (F6)

```bash
COMPLETED=$(curl -s -w "  -> HTTP %{http_code}" -X POST $B/uploads/$UPLOAD/complete -H "X-Channel: cooking_with_asha")
echo "$COMPLETED"
VIDEO=$(echo "$COMPLETED" | sed -E 's/.*"videoId":"([^"]+)".*/\1/')
echo "VIDEO=$VIDEO"
```
```
{"videoId":"2f4a0ce9-7514-4b47-910f-5c2295e21bc5","uploadId":"da93…","alreadyCompleted":false,"video":{"id":"2f4a0ce9-…","channel":"cooking_with_asha","title":"Masala dosa at home","contentType":"video/mp4","sizeBytes":600000,"sha256":"cf3b…84f0","publishedAt":"2026-12-20T04:47:39.757373Z","contentUrl":"/videos/2f4a0ce9-…/content"}}  -> HTTP 201
```

### Step 12 — Another channel cannot see it (F9)

```bash
curl -s -w "  -> HTTP %{http_code}\n" $B/uploads/$UPLOAD -H "X-Channel: travel_ravi"
```
```
{"error":"UPLOAD_NOT_FOUND","message":"no upload da93… for this channel"}  -> HTTP 404
```

### Step 13 — Watch: metadata, a range, the full file, an impossible range

```bash
curl -s -w "  -> HTTP %{http_code}\n" $B/videos/$VIDEO

curl -s -D - -o part.bin -H "Range: bytes=262100-262199" $B/videos/$VIDEO/content
dd if=sample.mp4 of=expected.bin bs=1 skip=262100 count=100 2>/dev/null
cmp part.bin expected.bin && echo "range matches the original bytes"

curl -s -o played.bin -w "HTTP %{http_code}, %{size_download} bytes\n" $B/videos/$VIDEO/content
cmp played.bin sample.mp4 && echo "full download matches the original file"

curl -s -i -H "Range: bytes=600000-" $B/videos/$VIDEO/content; echo
```
```
{"id":"2f4a0ce9-…","channel":"cooking_with_asha","title":"Masala dosa at home",…}  -> HTTP 200
HTTP/1.1 206 Partial Content
Content-range: bytes 262100-262199/600000
Content-type: video/mp4
Content-length: 100
Accept-ranges: bytes

range matches the original bytes
HTTP 200, 600000 bytes
full download matches the original file
HTTP/1.1 416
Content-range: bytes */600000
…
{"error":"RANGE_NOT_SATISFIABLE","message":"the video is 600000 bytes long"}
```
The range crosses the boundary between chunk 0 and chunk 1, and the bytes still match exactly.

### Step 14 — Complete again, a late chunk, and five completes at the same moment (F6)

```bash
curl -s -w "  -> HTTP %{http_code}\n" -X POST $B/uploads/$UPLOAD/complete -H "X-Channel: cooking_with_asha"
put 1 chunk-1

# A fresh upload with every chunk sent, then 5 parallel completes.
R=$(curl -s -X POST $B/uploads -H "X-Channel: cooking_with_asha" -H "Content-Type: application/json" \
  -d "{\"title\":\"Race test\",\"contentType\":\"video/mp4\",\"totalBytes\":$SIZE,\"fileSha256\":\"$FILE_SHA\"}" \
  | sed -E 's/.*"uploadId":"([^"]+)".*/\1/')
for ((i=0; i<N; i++)); do curl -s -o /dev/null -X PUT $B/uploads/$R/chunks/$i \
  -H "X-Channel: cooking_with_asha" -H "X-Chunk-Sha256: $(sha chunk-$i)" --data-binary @chunk-$i; done
for n in 1 2 3 4 5; do
  curl -s -o /dev/null -w "complete #$n -> HTTP %{http_code}\n" -X POST $B/uploads/$R/complete -H "X-Channel: cooking_with_asha" &
done; wait
$PSQL -c "SELECT count(*) AS videos_for_race_upload FROM videos WHERE upload_id = '$R';"
```
```
{"videoId":"2f4a0ce9-…",…,"alreadyCompleted":true,…}  -> HTTP 200
{"error":"UPLOAD_ALREADY_COMPLETED","message":"this upload is already published"}  -> HTTP 409
complete #1 -> HTTP 201
complete #5 -> HTTP 200
complete #2 -> HTTP 200
complete #4 -> HTTP 200
complete #3 -> HTTP 200
 videos_for_race_upload
------------------------
                      1
```
Exactly one `201` and one video row, whichever request happens to win. (The order of lines will vary.)

### Step 15 — Expiry (F8)

Waiting 24 hours is not practical, so we move the session's clock back in SQL:
```bash
E=$(curl -s -X POST $B/uploads -H "X-Channel: cooking_with_asha" -H "Content-Type: application/json" \
  -d "{\"title\":\"Expiry test\",\"contentType\":\"video/mp4\",\"totalBytes\":$SIZE,\"fileSha256\":\"$FILE_SHA\"}" \
  | sed -E 's/.*"uploadId":"([^"]+)".*/\1/')
$PSQL -c "UPDATE upload_sessions SET created_at = now() - interval '2 days', expires_at = now() - interval '1 minute' WHERE id = '$E';"
curl -s -w "  -> HTTP %{http_code}\n" -X PUT $B/uploads/$E/chunks/0 \
  -H "X-Channel: cooking_with_asha" -H "X-Chunk-Sha256: $(sha chunk-0)" --data-binary @chunk-0
curl -s -w "  -> HTTP %{http_code}\n" $B/uploads/$E -H "X-Channel: cooking_with_asha"
```
```
UPDATE 1
{"error":"UPLOAD_EXPIRED","message":"this upload expired at 2026-12-20T04:46:40.097829Z; start a new one"}  -> HTTP 410
{"uploadId":"ac69…","state":"EXPIRED",…,"missingChunks":["0-2"],…}  -> HTTP 200
```
(`created_at` is moved too, because the schema requires `expires_at > created_at`.)

### Step 16 — Every chunk is valid, but the file is wrong (F7)

```bash
WRONG=0000000000000000000000000000000000000000000000000000000000000000
W=$(curl -s -X POST $B/uploads -H "X-Channel: cooking_with_asha" -H "Content-Type: application/json" \
  -d "{\"title\":\"Wrong hash\",\"contentType\":\"video/mp4\",\"totalBytes\":$SIZE,\"fileSha256\":\"$WRONG\"}" \
  | sed -E 's/.*"uploadId":"([^"]+)".*/\1/')
for ((i=0; i<N; i++)); do curl -s -o /dev/null -X PUT $B/uploads/$W/chunks/$i \
  -H "X-Channel: cooking_with_asha" -H "X-Chunk-Sha256: $(sha chunk-$i)" --data-binary @chunk-$i; done
curl -s -w "  -> HTTP %{http_code}\n" -X POST $B/uploads/$W/complete -H "X-Channel: cooking_with_asha"
curl -s -w "  -> HTTP %{http_code}\n" -X POST $B/uploads/$W/complete -H "X-Channel: cooking_with_asha"
```
```
{"error":"FILE_CHECKSUM_MISMATCH","message":"assembled file SHA-256 cf3b…84f0 does not match declared 0000…0000"}  -> HTTP 422
{"error":"UPLOAD_FAILED","message":"this upload failed and must be restarted: assembled file SHA-256 cf3b…84f0 does not match declared 0000…0000"}  -> HTTP 409
```
The second call proves the `FAILED` state was **committed**, not rolled back.

### Step 17 — Invalid requests and a database outage

```bash
curl -s -w "  -> HTTP %{http_code}\n" -X POST $B/uploads -H "X-Channel: cooking_with_asha" -H "Content-Type: application/json" \
  -d '{"title":"","contentType":"image/png","totalBytes":0,"fileSha256":"abc"}'
curl -s -w "  -> HTTP %{http_code}\n" -X POST $B/uploads -H "Content-Type: application/json" \
  -d "{\"title\":\"x\",\"contentType\":\"video/mp4\",\"totalBytes\":10,\"fileSha256\":\"$FILE_SHA\"}"
curl -s -w "  -> HTTP %{http_code}\n" -X POST $B/uploads -H "X-Channel: cooking_with_asha" -d '{"title":"x","colour":1}'

docker compose stop db
curl -s -w "  -> HTTP %{http_code}\n" $B/health
curl -s -w "  -> HTTP %{http_code}\n" $B/uploads/$UPLOAD -H "X-Channel: cooking_with_asha"
docker compose start db          # wait a few seconds for it to become healthy
curl -s -w "  -> HTTP %{http_code}\n" $B/health
```
```
{"error":"VALIDATION_FAILED","message":"title must be 1 to 100 characters; contentType must look like video/mp4; totalBytes must be between 1 and 52428800; fileSha256 must be 64 hexadecimal characters"}  -> HTTP 400
{"error":"CHANNEL_REQUIRED","message":"send your channel handle in the X-Channel header"}  -> HTTP 401
{"error":"INVALID_JSON","message":"request body must be a JSON object with the documented fields"}  -> HTTP 400
{"status":"DEGRADED","database":"DOWN"}  -> HTTP 503
{"error":"DATABASE_UNAVAILABLE","message":"the database is not reachable; try again shortly"}  -> HTTP 503
{"status":"UP","database":"UP"}  -> HTTP 200
```
(The outage lines were observed by stopping PostgreSQL directly; with Compose, `stop db` has the same effect.)

### Step 18 — Inspect the rows in PostgreSQL

```bash
$PSQL -c "SELECT left(id::text, 8) AS upload, title, status, total_chunks,
       (SELECT count(*) FROM upload_chunks c WHERE c.upload_id = s.id) AS have,
       expires_at <= now() AS expired
FROM upload_sessions s ORDER BY created_at;"
$PSQL -c "SELECT chunk_index, size_bytes, left(sha256, 12) AS sha_prefix, received_at
FROM upload_chunks WHERE upload_id = '$UPLOAD' ORDER BY received_at;"
$PSQL -c "SELECT left(v.id::text, 8) AS video, ch.handle, v.title, v.size_bytes, left(v.upload_id::text, 8) AS upload
FROM videos v JOIN channels ch ON ch.id = v.channel_id ORDER BY v.published_at;"
```
```
  upload  |        title        |  status   | total_chunks | have | expired
----------+---------------------+-----------+--------------+------+---------
 ac69d11a | Expiry test         | UPLOADING |            3 |    0 | t
 da93639d | Masala dosa at home | COMPLETED |            3 |    3 | f
 29ac3146 | Race test           | COMPLETED |            3 |    3 | f
 4df5d2e8 | Wrong hash          | FAILED    |            3 |    3 | f

 chunk_index | size_bytes |  sha_prefix  |           received_at
-------------+------------+--------------+----------------------------------
           0 |     262144 | 3e5ccf96ab46 | 2026-12-20 10:17:39.602864+05:30
           2 |      75712 | c5e0298fdf57 | 2026-12-20 10:17:39.621372+05:30
           1 |     262144 | d5e74fffe68f | 2026-12-20 10:17:39.665694+05:30

  video   |      handle       |        title        | size_bytes |  upload
----------+-------------------+---------------------+------------+----------
 2f4a0ce9 | cooking_with_asha | Masala dosa at home |     600000 | da93639d
 96e5de0a | cooking_with_asha | Race test           |     600000 | 29ac3146
```
What to notice: chunk 1 arrived **last** (resume); there is **one** chunk row per index despite the retries; the race produced **one** video; the failed and expired sessions produced **none**.

Try this yourself: `$PSQL -c "EXPLAIN SELECT chunk_index FROM upload_chunks WHERE upload_id = '$UPLOAD' ORDER BY chunk_index;"` and look for `upload_chunks_pkey`.

### Step 19 (optional) — Run the integration tests against the Compose database

With JDK 21 and Maven installed locally:
```bash
TEST_DB_URL=jdbc:postgresql://localhost:5433/youtube mvn test
```
Or without installing anything (the network name is `<folder>_default`, here `youtube_default`; on Git Bash prefix with `MSYS_NO_PATHCONV=1`):
```bash
docker run --rm --network youtube_default -v "$PWD":/w -w /w \
  -e TEST_DB_URL=jdbc:postgresql://db:5432/youtube maven:3.9-eclipse-temurin-21 mvn -B -q test
```
**Expect:** `Tests run: 25, Failures: 0`. **Warning:** the tests empty the upload and video tables.

### Step 20 — Stop

```bash
docker compose down        # stops containers, keeps the data volume
docker compose down -v     # also deletes the data; the schema reloads on the next "up"
rm -f sample.mp4 chunk-* part.bin expected.bin played.bin
```

### Likely setup problems and quick fixes

| Symptom | Fix |
|---|---|
| `port is already allocated` (8080 or 5433) | Stop what uses it, or change the left side of `ports:` in `compose.yaml` (for example `"8081:8080"`) and update `B` |
| `relation "upload_sessions" does not exist` | The volume was created before the schema existed. Run `docker compose down -v`, then `up --build -d` |
| You edited `schema.sql` and nothing changed | Same: the schema only runs on an empty volume, so use `down -v` |
| Build fails downloading dependencies | Check internet/proxy access to Maven Central and Docker Hub, then re-run `docker compose build` |
| `CHUNK_SIZE_MISMATCH` on every chunk | `CHUNK` in step 1 does not match `CHUNK_SIZE_BYTES` in `compose.yaml` |
| `sha: command not found` or empty hashes | Re-run the `sha()` line from step 1 in the same terminal |
| `curl: (7) Failed to connect` | The app is still starting; check `docker compose logs app` |
| Windows: odd `curl` errors | Use Git Bash or WSL, not PowerShell |

---

## Part 14 — Connect the design to the implementation

| System design decision | Why it matters | Diagram or database element | Code file and method | How I can observe it running |
|---|---|---|---|---|
| **Resumable sessions (unique feature)** | Big uploads survive disconnects | State machine 7.3; `upload_sessions` | `UploadService.create` | Step 5 |
| Server chooses chunk size; stored per session | Predictable offsets; config changes do not break sessions | `upload_sessions.chunk_size`, plan `CHECK` | `UploadService.create`, `ChunkPlan` | Step 5 `chunkSize`, step 10 |
| Per-chunk checksum before the DB | Corruption costs nothing and is caught early | `upload_chunks.sha256` | `UploadService.putChunk` (hash before `inTransaction`) | Step 9 |
| At-most-once chunk per index | Safe blind retries | PK `(upload_id, chunk_index)` | `UploadRepository.insertChunkIfAbsent`, `findChunkSha` | Step 8 `ALREADY_RECEIVED`; step 18 one row per index |
| Different bytes at a stored index = conflict | Never silently overwrite verified data | No `UPDATE` on chunks | `UploadService.putChunk` → `CHUNK_CONFLICT` | Step 8 `409` |
| Resume from the gap | Re-send only what is missing | PK index scan | `UploadService.progress`, `ChunkPlan.missingRanges` | Step 6 `missingChunks` |
| Shared lock for chunks, exclusive for complete | Parallel chunk writes, frozen set at complete | Sequence 8.6 | `lockSessionShared`, `lockSessionExclusive` | Step 14 late chunk `409`; test `completedUploadRefusesLateChunks…` |
| Exactly one video per upload | No duplicates from double taps or retries | `videos.upload_id UNIQUE` | `UploadService.complete` | Step 14: one `201`, count = 1 |
| Whole-file hash at complete | Proves the end result | `file_sha256` | `UploadService.complete` (digest over `forEachChunk`) | Step 16 `422` |
| Commit the failure before reporting it | Retries see the truth | `status = FAILED`, `failure_reason` | `Completion` record in `complete` | Step 16 second call `409 UPLOAD_FAILED` |
| Lazy expiry with the DB clock | No extra job; all servers agree | `expires_at <= now()` | `UploadRepository.selectSession`, `requireAcceptingChunks` | Step 15 `410`, `EXPIRED` |
| Ownership as 404 | No information leak | `channel_id` FK | `UploadService.owned` | Step 12 |
| Chunks are the stored video | No 2× copy; ranges touch only needed chunks | `videos.upload_id → upload_chunks` | `VideoService.prepare/stream`, `writeSlice` | Step 13 `206`, `cmp` matches |
| Fast failure when the DB is down | No stuck threads | `connectTimeout=3` | `Db`, `Api.isConnectionProblem` | Step 17 `503` |
| Bounded memory | Huge bodies cannot exhaust RAM | 8 MiB cap, 16 threads, fetch size 4 | `Api.readBody`, `Api.start`, `forEachChunk` | Send a 9 MiB body: `HTTP 413 CHUNK_TOO_LARGE` (curl may also print exit code 56, because the server stops reading the rest of the body) |

### What the working project demonstrates

A complete creator-to-viewer path (start → chunks → resume → complete → watch with ranges) where **every retry is safe, every race has one winner, and every published byte is verified**, using nothing but Java, PostgreSQL and Docker.

### Discussed only, not implemented

Object storage, signed direct uploads, transcoding and adaptive streaming, CDN, message queues, metadata caching, sharding, replication and failover, real authentication, cleanup of expired sessions, connection pooling, rate limiting, view counts, search, comments, recommendations.

### Why they were left out

Each one is either a separate system (transcoding, CDN, search), needs infrastructure outside the allowed stack (object storage, queues, caches), or would hide the lesson this project is built around: **a multi-request upload must behave like one correct operation.**

### What to build next (in this order)

1. **Expired-session cleanup job**: a scheduled thread that takes `FOR UPDATE … SKIP LOCKED` on expired `UPLOADING` sessions and deletes them (the chunks cascade). Add the partial index on `expires_at`. You will learn why the cleaner must use the same lock as complete.
2. **Asynchronous verification**: add a `VERIFYING` status; complete flips the status in one short transaction and a worker thread hashes the file and publishes. Measure how long the lock is held before and after.
3. **Idempotency-Key on `POST /uploads`**, and compare the cost with the current "empty sessions expire" approach.
4. **A "channel's videos" endpoint with keyset pagination**, plus the `videos (channel_id, published_at DESC)` index, and look at `EXPLAIN` before and after.
5. **A connection pool and a small load test** of chunk uploads, to measure (not guess) the Stage 2 predictions in Part 11.

---

## Part 15 — Interview questions and answers

Every question has: **Simple answer** (say it aloud in 20–40 seconds), **Understand it** (for you), and **Follow-up** (what comes next). Q30–Q41 are the dedicated **unique feature** section.

### A. Requirements and scope

**Q1. What are the core functional requirements of YouTube?**
- *Simple answer:* Creators upload videos; viewers watch them. Then come metadata, search, comments, likes, subscriptions and recommendations. In an interview I focus on upload and watch, because they drive the architecture.
- *Understand it:* Everything else is a feature on top of a video that exists and plays. Naming the core first shows you can prioritise.
- *Follow-up:* "What would you leave out of a 45-minute design?" — Recommendations, ads and comments, unless the interviewer asks for them. I would mention them in one sentence.

**Q2. What are the most important non-functional requirements?**
- *Simple answer:* Uploads must be reliable and never corrupt or duplicate a video. Playback must start fast and not buffer. And the system must handle huge storage and bandwidth cheaply.
- *Understand it:* Each requirement maps to a mechanism: reliability → resumable uploads; fast playback → CDN plus adaptive bitrate; cost → object storage, cold tiers, caching.
- *Follow-up:* "Strong or eventual consistency?" — Strong for upload state and ownership, where money and trust are involved. Eventual is fine for view counts, recommendations and "your video is processing".

**Q3. What does your project actually implement?**
- *Simple answer:* The upload path and basic playback: resumable chunked uploads with checksums, retry-safe chunk writes, resume, race-safe publish-once, and byte-range streaming. It uses Java 21, PostgreSQL and Docker Compose.
- *Understand it:* Be precise about what exists. There is no transcoding, no CDN and no object storage, and you say so before the interviewer asks.
- *Follow-up:* "Why store bytes in Postgres?" — Only because of the project's constraint to Java + Postgres + Docker. In production the bytes go to object storage and Postgres keeps the metadata.

**Q4. What is out of scope, and why?**
- *Simple answer:* Transcoding, CDN, search, comments, recommendations and real authentication. They are separate systems, or they need infrastructure outside my stack.
- *Understand it:* Saying "out of scope" with a reason sounds senior; silently ignoring something sounds like you missed it.
- *Follow-up:* "If you had one more week?" — The cleanup job and asynchronous verification, because they make the existing feature production-shaped.

**Q5. Who are the users and what do they care about?**
- *Simple answer:* Creators care that uploads finish and arrive intact. Viewers care about fast start and no buffering. The platform cares about cost and abuse.
- *Understand it:* Different users produce different requirements: the upload side is about correctness, the view side about latency and bandwidth.
- *Follow-up:* "Which side is harder?" — The view side at scale, because of bandwidth; the upload side for correctness.

### B. Architecture and request flow

**Q6. Walk me through the high-level architecture.**
- *Simple answer:* Clients talk to an API layer. Uploads go to an upload service that tracks sessions in a metadata database and writes bytes to object storage. When an upload completes, an event triggers transcoding workers that produce several qualities as short segments, stored again in object storage and served through a CDN. Viewers get metadata from the API and video segments from the CDN.
- *Understand it:* There are two data paths: **small metadata through the database**, and **large bytes through object storage and the CDN**. The project implements a small version of the upload service and the metadata database.
- *Follow-up:* "Where is the database in the watch path?" — Only for metadata, and that is usually cached. The video bytes never touch it.

**Q7. How does a chunk upload move through your code?**
- *Simple answer:* `Api` reads the body with a size limit. `UploadService` checks the checksum before touching the database, then opens a transaction, takes a shared lock on the session, checks owner, status, expiry, index and size, inserts the chunk if absent, and commits. `Api` returns 201, or 200 for a retry.
- *Understand it:* The order is deliberate: cheap checks first, the database last.
- *Follow-up:* "Why check the checksum outside the transaction?" — A bad chunk then costs no connection and no lock, and the client simply re-sends it.

**Q8. Why separate controller, service and repository layers?**
- *Simple answer:* So each rule has one home. The API knows HTTP, the service knows the rules and the transaction boundaries, the repositories know SQL. I can point at one file for every rule.
- *Understand it:* For example, if you move to object storage, only the repository and storage code changes; `UploadService`'s rules stay the same.
- *Follow-up:* "Isn't that over-engineering for 11 files?" — It costs almost nothing here and makes tests and explanations easier. I don't add interfaces or factories that I don't need.

**Q9. Where does each important rule live?**
- *Simple answer:* Input shape in `Api`; business rules in `UploadService`; final guarantees in PostgreSQL: the primary key for one chunk per index, `UNIQUE` for one video per upload, and `CHECK`s for consistent sizes.
- *Understand it:* The database rules still hold if a future code change has a bug. That is "defence in depth".
- *Follow-up:* "Why not put everything in the database?" — Some rules need context the database does not have, such as "who is calling" or "what is the client's declared hash".

**Q10. How does playback work in your project, and at scale?**
- *Simple answer:* In my project the player sends a `Range` header and gets `206` with just those bytes, read from the chunks that overlap the range. At scale, videos are cut into segments of a few seconds in several qualities, and the player picks a quality based on bandwidth and fetches segments from a CDN.
- *Understand it:* Ranges are the simple version of the same idea: fetch a piece, not the whole file.
- *Follow-up:* "What is adaptive bitrate?" — The player switches between qualities segment by segment, depending on measured bandwidth. It goes down instead of buffering.

### C. API design

**Q11. Why is the chunk upload a PUT to `/uploads/{id}/chunks/{index}`?**
- *Simple answer:* Because chunk *i* is a specific resource with a fixed meaning, and putting the same bytes there again has the same effect. That is exactly PUT's contract: idempotent replacement at a known address.
- *Understand it:* With `POST /chunks` the server would have to guess the position, and a retry could append a duplicate.
- *Follow-up:* "But you don't replace on PUT, you reject different bytes." — Right. It is stricter than plain PUT, because chunks are immutable once verified. Same bytes → success; different bytes → 409.

**Q12. Why does a retry return 200 and the first write 201?**
- *Simple answer:* Both mean success. 201 says "I created it now"; 200 says "it was already there". A client can just treat both as done, and logs can tell them apart.
- *Understand it:* The important thing is that a retry is not an error. Returning 409 for an identical retry would make clients give up on a successful upload.
- *Follow-up:* "Should a client ever care about the difference?" — Mostly for metrics: a high rate of 200s means many lost responses, which points to a network problem.

**Q13. Is `POST /uploads/{id}/complete` idempotent?**
- *Simple answer:* Yes, by design. The first call publishes and returns 201; any later call returns the same video with `alreadyCompleted: true` and 200.
- *Understand it:* HTTP does not make POST idempotent; our status check and the unique key do.
- *Follow-up:* "And creating a session?" — Not idempotent: a retry creates an extra empty session that expires. I accepted that because it is cheap and harmless; an Idempotency-Key would fix it if needed.

**Q14. Why return 404, not 403, for another channel's upload?**
- *Simple answer:* 403 would confirm that the upload id exists. 404 reveals nothing, and the caller has no right to know either way.
- *Understand it:* It is a common pattern for private resources.
- *Follow-up:* "Doesn't that make debugging harder?" — Slightly, so server logs record the real reason; the client response does not.

### D. Database modelling and indexes

**Q15. What tables do you have and why?**
- *Simple answer:* `channels` for ownership, `upload_sessions` for the promise and the state of each upload, `upload_chunks` for received pieces, and `videos` for what viewers can watch.
- *Understand it:* Separating sessions from videos keeps half-finished uploads out of everything viewers see.
- *Follow-up:* "Why not just a `status` column on `videos`?" — An upload can fail or expire and never become a video. Keeping them apart also gives the `UNIQUE (upload_id)` guarantee.

**Q16. What is the primary key of `upload_chunks`, and why does it matter so much?**
- *Simple answer:* `(upload_id, chunk_index)`. It guarantees one chunk per position, which makes retries safe, and its index makes "which chunks do I have?" and "read chunks 3 to 5" fast.
- *Understand it:* One constraint gives you correctness and performance together.
- *Follow-up:* "Why not a surrogate id?" — Then you would need a separate unique constraint on the pair anyway. The natural key is the real identity.

**Q17. Why store `chunk_size` in each session?**
- *Simple answer:* So that changing the server's default chunk size does not break uploads already in progress. Each session keeps the plan it started with.
- *Understand it:* This is a general rule: store the parameters a long-running process was started with.
- *Follow-up:* "What else should be versioned like that?" — For example, the hashing algorithm, if you ever change it.

**Q18. Which constraints protect correctness, and which rule can't the schema express?**
- *Simple answer:* The PK on chunks, `UNIQUE` on `videos.upload_id`, the `CHECK` that total chunks matches size and chunk size, the `CHECK`s tying status to `completed_at` and `failure_reason`, and the byte-length `CHECK`. The schema cannot easily say "chunk index < the session's total chunks", because a `CHECK` cannot read another table. Java enforces that; a trigger could too.
- *Understand it:* Know the limits of declarative constraints.
- *Follow-up:* "Would you add the trigger?" — Possibly in production, as a second safety net; it costs a lookup per insert.

**Q19. Did you add extra indexes? Why not?**
- *Simple answer:* No. Every query uses a primary key or unique index already. I would add a partial index on `expires_at` for a cleanup job, and `(channel_id, published_at)` for a channel page. Neither exists yet.
- *Understand it:* Each index costs write time and space. You add one for a query, not "just in case".
- *Follow-up:* "How do you check an index is used?" — `EXPLAIN` (or `EXPLAIN ANALYZE`). In my run, the query on chunks showed `upload_chunks_pkey`.

### E. Capacity estimates

**Q20. Estimate upload bandwidth.**
- *Simple answer:* Assuming 1 million uploads a day at 300 MB each, that is 300 TB a day, about 3.5 GB/s or 28 Gbit/s on average, and around 85 Gbit/s at a 3× peak. These are my assumptions, not real numbers.
- *Understand it:* 300 TB / 86,400 s ≈ 3.5 GB/s. Multiply by 8 for bits.
- *Follow-up:* "What does that imply?" — Many stateless upload servers in several regions, streaming straight to object storage; nothing on that path can be a single box.

**Q21. Estimate viewing bandwidth and compare.**
- *Simple answer:* With 100 million daily viewers watching 5 videos of 8 minutes at 2 Mbit/s, about 2.8 million people watch at any moment, so about 5.6 Tbit/s. That is roughly 200 times the upload bandwidth, so a CDN is mandatory.
- *Understand it:* 4 billion watch-minutes / 1,440 minutes ≈ 2.8 M concurrent viewers.
- *Follow-up:* "How would you reduce it?" — Better compression codecs, lower default quality on mobile, and caching popular videos at the edge.

**Q22. Does metadata fit in a relational database?**
- *Simple answer:* Yes. About 1 KB per video and a million videos a day is about 1 GB a day, a few hundred GB a year. That is fine for a relational database, with partitioning or sharding later. The bytes are the problem, not the metadata.
- *Follow-up:* "And the chunk tracking rows?" — About 7 GB a day without bytes, and deletable after completion, so they can be partitioned by day.

### F. Concurrency and consistency

**Q23. What does `SELECT … FOR SHARE` do here?**
- *Simple answer:* It locks the session row in a shared mode. Many chunk uploads can hold it together, but nothing can change the row or lock it exclusively until they finish.
- *Understand it:* Think of a reading room: many readers at once, but nobody may rearrange the shelves while they are there.
- *Follow-up:* "Why not lock nothing for chunk writes?" — Then a chunk could be written while complete is verifying, and the verified file would no longer be the stored file.

**Q24. What does `SELECT … FOR UPDATE` do in complete?**
- *Simple answer:* It takes an exclusive lock on the session. It waits for in-flight chunk writes, blocks new ones, and blocks a second complete. So exactly one complete runs per session, and it sees a frozen set of chunks.
- *Understand it:* In PostgreSQL's READ COMMITTED mode, when a waiting `FOR UPDATE` finally gets the row, it sees the newest committed version. That is why the second caller sees `COMPLETED`.
- *Follow-up:* "Is the `UNIQUE` on `upload_id` then redundant?" — It is a backstop. If a future code path forgot the lock, the database would still refuse a second video.

**Q25. Two identical chunk retries arrive at the same moment. What happens?**
- *Simple answer:* Both insert with `ON CONFLICT DO NOTHING`. The second one waits on the primary key until the first commits, then inserts nothing. It then reads the stored hash, sees it matches, and returns `ALREADY_RECEIVED`. One row.
- *Understand it:* If the first had rolled back, the second would have inserted the chunk itself. Either way the outcome is correct.
- *Follow-up:* "Why a separate SELECT after the insert?" — Under READ COMMITTED each statement takes a fresh snapshot, so the SELECT sees the row the other transaction just committed.

**Q26. Why not SERIALIZABLE isolation instead of locks?**
- *Simple answer:* SERIALIZABLE would also be correct, but it aborts conflicting transactions and the app must retry them. Explicit locks say exactly what I want, shared for chunks and exclusive for completion, without retry loops.
- *Follow-up:* "When would you choose SERIALIZABLE?" — When the rule depends on many rows that are hard to lock explicitly, such as "no more than 3 active uploads per channel" across concurrent inserts.

### G. Failures and recovery

**Q27. The client's connection drops in the middle of a chunk. What happens?**
- *Simple answer:* The transaction never commits, so PostgreSQL rolls it back. Progress still lists that chunk as missing, and the client re-sends it.
- *Follow-up:* "What if the drop happens after commit, before the response?" — The chunk is stored; the retry gets 200 `ALREADY_RECEIVED`.

**Q28. The database goes down. What do users see?**
- *Simple answer:* A fast 503 `DATABASE_UNAVAILABLE`, thanks to a 3-second connect timeout. Nothing is lost, because all state is in the database and every successful response came after a commit. When the database comes back, clients resume.
- *Understand it:* In my local test, stopping PostgreSQL gave 503 in about 2 ms, and the app recovered without a restart.
- *Follow-up:* "At scale?" — A replica with automatic failover, a pool with health checks, and client retry with exponential back-off and jitter.

**Q29. The app server crashes mid-upload. What is lost?**
- *Simple answer:* Only the requests in flight; they roll back. Sessions and chunks are in PostgreSQL, so the client asks for progress and resumes, even against a different server.
- *Follow-up:* "So the app is stateless?" — Yes, and that is why you can run many of them behind a load balancer.

### H. The unique feature: Resumable Upload Sessions

**Q30. Why did you choose resumable uploads as the unique feature?**
- *Simple answer:* Because it is the most fragile path in YouTube: huge files over unreliable networks. And it teaches idempotency, integrity and concurrency in one small feature. I considered view counting and a transcoding job pipeline, but those overlapped my earlier projects, and transcoding needs tools outside my stack.
- *Follow-up:* "Do real platforms do this?" — Yes. Resumable, chunked uploads are standard for large media, and YouTube's public API offers a resumable upload protocol. My version is simplified.

**Q31. What happens when a session is created?**
- *Simple answer:* The client declares title, type, total size and the whole file's SHA-256. The server validates them, chooses the chunk size, computes the number of chunks, stores the session with a 24-hour expiry, and returns the upload id and the plan.
- *Understand it:* The declared hash is the "promise" that complete checks at the end.
- *Follow-up:* "Why does the server choose the chunk size?" — So offsets are just index × size and sizes can be verified exactly. The server can also tune it for its storage backend.

**Q32. How does resume work?**
- *Simple answer:* The client calls `GET /uploads/{id}` and gets the missing chunks as ranges, for example `["2-3", "5-6"]`. It sends only those. The list comes from an ordered scan of the primary key.
- *Understand it:* No offsets need to be remembered on the phone; the server is the source of truth.
- *Follow-up:* "Why ranges instead of a list of numbers?" — A 2 GB upload with 8 MiB chunks has 256 chunks; ranges keep the response small when most are missing or most are present.

**Q33. How do you detect a corrupted chunk?**
- *Simple answer:* Each chunk carries its SHA-256 in a header. The server hashes the received bytes and compares before storing anything. A mismatch is 400 and the client re-sends just that chunk.
- *Follow-up:* "Isn't TCP's checksum enough?" — TCP's checksum is weak and only covers one hop. Proxies, buggy clients or storage can still damage data. An end-to-end hash is cheap insurance.

**Q34. How do you make chunk retries safe?**
- *Simple answer:* The primary key allows one chunk per index. The insert uses `ON CONFLICT DO NOTHING`; if nothing was inserted, I compare the stored hash. Same hash means a retry, and I return 200.
- *Follow-up:* "Why compare the hash instead of just returning success?" — Because the second request might not be a retry; it might be a bug sending different bytes.

**Q35. Why reject different bytes at an existing index instead of overwriting?**
- *Simple answer:* A stored chunk was already verified. Overwriting it silently could turn a good upload into a corrupted one, and it would hide a client bug. A 409 conflict makes the problem visible.
- *Follow-up:* "What should the client do?" — It is a client bug, so log it and restart the upload; there is no automatic fix.

**Q36. How do you make sure only one video is published?**
- *Simple answer:* Complete locks the session `FOR UPDATE`, checks the status, and in the same transaction inserts the video and marks the session `COMPLETED`. A second call waits, sees `COMPLETED`, and returns the same video. `videos.upload_id UNIQUE` is the safety net.
- *Understand it:* In my run, five parallel completes gave one 201 and four 200s, and exactly one video row.
- *Follow-up:* "What if the response of the first complete is lost?" — The client retries and gets the same video with `alreadyCompleted: true`.

**Q37. Could a chunk change after the file is verified?**
- *Simple answer:* No. Chunk writes hold a shared lock on the session; complete needs the exclusive lock. So a chunk write either finishes before verification or waits and then sees `COMPLETED` and gets 409. And once completed, chunks are never updated.
- *Follow-up:* "Does this slow down uploads?" — Only for that one session, and only while complete runs. Other uploads are unaffected.

**Q38. Every chunk passed its checksum. Why hash the whole file again?**
- *Simple answer:* Per-chunk checks prove each piece arrived intact, not that the pieces belong to the right file or sit at the right positions. Hashing all chunks in order and comparing with the declared hash proves the final file is exactly what the client had.
- *Understand it:* If that fails, I mark the session `FAILED` and **commit** before returning 422, so a retry does not repeat the work.
- *Follow-up:* "That's slow for 5 GB." — Yes. At scale I would verify asynchronously (a `VERIFYING` state and a worker), or compare a hash of chunk hashes, which can be checked without re-reading every byte.

**Q39. How does expiry work, and why lazily?**
- *Simple answer:* Each session has `expires_at`. Every write compares it with PostgreSQL's `now()`; if expired, it returns 410. No background job is needed to refuse writes, and all servers agree because they use the database clock.
- *Follow-up:* "But the bytes stay?" — Yes, that is a limitation. The first thing I would add is a cleanup job using a partial index on `expires_at`, taking the same `FOR UPDATE` lock so it cannot delete a session that is being completed.

**Q40. How is ownership enforced?**
- *Simple answer:* Every upload request names a channel; the session's `channel_id` must match, otherwise 404. Real authentication is out of scope; the header is a deliberate learning shortcut.
- *Follow-up:* "How would you do it for real?" — OAuth tokens validated at the gateway, with the channel id taken from the token, not from a header the client controls.

**Q41. What are the feature's limitations, and how would it evolve?**
- *Simple answer:* Bytes in Postgres, hashing inside the lock, no cleanup, non-idempotent create, no reuse of chunks after expiry. Evolution: object storage with signed direct uploads, async verification, a cleanup job, and then handing the verified file to a transcoding pipeline.
- *Follow-up:* "With direct-to-storage uploads, how does your server know a chunk arrived?" — Either the client reports it with the storage's checksum and the server verifies it, or storage sends an event. The chunk-table rules stay the same.

### I. Bottlenecks, scaling and trade-offs

**Q42. What breaks first as usage grows?**
- *Simple answer:* Storing bytes in PostgreSQL: database size, WAL volume and backups. Then the lock held during hashing, then connection setup per request, then storage leaked by abandoned sessions.
- *Follow-up:* "How would you confirm it?" — Database size and WAL rate, p99 latency of complete, lock wait time in `pg_locks`, connection counts.

**Q43. How do you scale the upload service?**
- *Simple answer:* It is stateless, so run many instances behind a load balancer. Move bytes to object storage, ideally uploaded directly by the client with signed URLs, so servers handle only metadata.
- *Follow-up:* "What about the metadata database?" — It is fine for a while. Later: read replicas for reads, and sharding by video id or channel id.

**Q44. Why a CDN, and what does it cache?**
- *Simple answer:* Viewing bandwidth is around 200 times upload bandwidth. A CDN stores popular video segments close to viewers, so most requests never reach the origin.
- *Follow-up:* "What about the long tail of rarely watched videos?" — They are served from origin storage on a cache miss; the CDN mostly helps the popular head.

**Q45. Why transcode at all?**
- *Simple answer:* The original file may be huge, in an odd format, or too high quality for a slow phone connection. Transcoding produces standard formats in several qualities, cut into segments, so players can adapt to bandwidth.
- *Follow-up:* "Sync or async?" — Async: a queue and workers. Transcoding takes minutes, so the video shows "processing" until it is ready.

**Q46. Compare "keep the chunks as the video" with "assemble one file".**
- *Simple answer:* Keeping chunks avoids copying the file again and lets range reads touch only the needed chunks. Assembling one file is simpler for tools such as transcoders. In my project I keep chunks; with object storage, multipart upload assembles on the storage side for free.
- *Follow-up:* "Which would you choose at scale?" — Assemble in storage (multipart complete), because the transcoder wants one object and the storage does the work.

### J. Java, SQL and Docker

**Q47. Why the JDK HTTP server instead of Spring Boot?**
- *Simple answer:* To keep every routing, header and transaction decision visible in a small codebase. Spring Boot would be my choice for a real service: validation, metrics and a connection pool come built in.
- *Follow-up:* "What would change with Spring?" — `Api` becomes controllers, `Db.inTransaction` becomes `@Transactional`, and the rules in `UploadService` stay the same.

**Q48. How do you stream large results from PostgreSQL in JDBC?**
- *Simple answer:* Turn auto-commit off and set a fetch size. The PostgreSQL driver then uses a cursor and fetches a few rows at a time instead of loading everything into memory.
- *Follow-up:* "What if you forget?" — The driver loads the whole result set, so a 50 MiB video sits in memory for every viewer.

**Q49. Why does `complete` return a value instead of throwing on a hash mismatch?**
- *Simple answer:* Throwing inside the transaction would roll back the `FAILED` status. I return the outcome so it commits, then throw outside, so the error is both reported and remembered.
- *Follow-up:* "Where else does that pattern matter?" — Anywhere a failure must be recorded, such as an attempt counter or an audit log.

**Q50. Explain `INSERT … ON CONFLICT DO NOTHING`.**
- *Simple answer:* Insert the row unless it would violate a unique key; in that case do nothing and report 0 rows. It turns "check then insert" (which has a race) into one atomic statement.
- *Follow-up:* "Why not `ON CONFLICT DO UPDATE`?" — Because chunks must never change once stored.

**Q51. What does the Docker setup look like?**
- *Simple answer:* Two containers: PostgreSQL with the schema loaded on first start and a health check, and the app built by a two-stage Dockerfile. The app waits for the database to be healthy. Configuration comes from environment variables.
- *Follow-up:* "Why two stages?" — The final image has only a JRE and the jar: smaller and safer, with no build tools.

**Q52. How do you test the race conditions?**
- *Simple answer:* Integration tests against real PostgreSQL start 8 completes, or 6 identical chunk uploads, at the same instant using a `CountDownLatch`, then assert one video or one row.
- *Follow-up:* "Does one passing run prove it?" — No. I ran the suite several times, and the guarantee comes from the locks and keys, not from luck. The tests check that I used them correctly.

### K. When the interviewer changes the assumptions

**Q53. "Uploads are 50 GB." What changes?**
- *Simple answer:* Hashing everything at complete inside a lock is no longer acceptable. I would verify asynchronously, use bigger chunks, allow parallel chunk uploads (already supported), and upload directly to object storage. I would also raise the session expiry.
- *Follow-up:* "Can you avoid re-reading 50 GB?" — Yes: store chunk hashes and verify a hash of hashes, or compute a running hash as chunks arrive in order.

**Q54. "Uploads must be resumable across devices — start on the phone, finish on a laptop."**
- *Simple answer:* The session is already server-side; the second device needs the upload id (for example, a list of the channel's open sessions) and the same file. Because the whole-file hash is declared, the server can check that the laptop's file is the same one.
- *Follow-up:* "What new endpoint?" — `GET /uploads?state=UPLOADING` for the channel, with an index on `(channel_id, status)`.

**Q55. "We want to deduplicate: the same file uploaded twice should be stored once."**
- *Simple answer:* The declared `fileSha256` already identifies content. At session start, look up a completed upload with the same hash and size and reuse its stored bytes, keeping separate video rows. But be careful: cross-user deduplication can leak whether someone else has a file, so many systems only deduplicate within one account.
- *Follow-up:* "What about deleting?" — Shared storage then needs reference counting before it can be removed.

### Mock interview walkthrough

**The 3-minute overview (say this first):**
> "YouTube has two core flows: creators upload, viewers watch. The bytes dominate everything. With my assumptions, about 300 TB a day comes in and around 5.6 Tbit/s goes out, so viewing bandwidth is about 200 times upload. That pushes me to keep bytes in object storage and serve them through a CDN, while a relational database holds only metadata, about 1 GB a day.
> On the upload side, clients create an upload session, send the file in fixed-size chunks, each with a checksum, and then call complete. Completion triggers an asynchronous transcoding pipeline that produces several qualities as short segments for adaptive streaming. On the watch side, the player gets metadata from the API and segments from the CDN.
> I built the upload core as a small project in Java and PostgreSQL: resumable sessions, verified chunks, safe retries, resume from the gap, and exactly-once publishing, plus range-based playback. Transcoding, CDN and object storage are discussed, not built."

**When asked to go deeper on the unique feature:**
> "The key decision is that a chunk is identified by (upload id, index), which is the primary key. Every chunk carries its SHA-256, and I check it before touching the database. The insert is `ON CONFLICT DO NOTHING`: if the index exists with the same hash, it's a retry and I return 200; a different hash is a 409 conflict, because I never overwrite verified data.
> Chunk writes take a shared lock on the session row, so many can run in parallel. Complete takes an exclusive lock, so it waits for in-flight chunks and blocks a second complete. Inside that lock it checks that all chunks are present, re-hashes the whole file in order, and compares with the hash the client declared at the start. Then it inserts the video and marks the session completed in one transaction. A unique constraint on `videos.upload_id` is the backstop. When I fired five completes at once, I got one 201, four 200s, and one video row.
> If the whole-file hash doesn't match, I mark the session FAILED and commit that before returning 422, so retries don't repeat the work."

**When asked about an important trade-off:**
> "The biggest one is hashing inside the lock. It makes correctness easy to prove: nothing can change while I verify. But the lock is held for as long as hashing takes, which is fine for 50 MB and bad for 5 GB. At scale I'd switch to a short transaction that moves the session to VERIFYING, then verify in a worker and publish. That adds a state and eventual consistency, 'your video is processing', which YouTube has anyway because of transcoding. I'd make that change when p99 complete latency or lock wait time shows it's needed."

---

## Final consistency check

| Check | Status |
|---|---|
| System design is the main focus and comes before code | ✅ Parts 1–11 precede Part 12 |
| Exactly one title-specific unique feature was selected | ✅ Resumable Upload Sessions; view counting and transcoding jobs rejected and not implemented |
| The feature is useful, simple enough, and actually implemented | ✅ `UploadService` + `UploadRepository` + schema; 13 integration tests |
| The feature appears in requirements, architecture, APIs, schema, code, runnable examples and interview prep | ✅ See the traceability table below |
| Diagrams match the files and behaviour | ✅ The class diagram lists the real classes and methods; the sequence diagrams match `putChunk` / `complete`; the ER diagram matches `schema.sql` |
| Every code file has an importance and purpose explanation | ✅ All 20 files in Part 12 (`.dockerignore` and `.gitignore` explained together) |
| Code comments are useful and natural | ✅ They explain decisions (lock modes, commit-before-report, check order), not syntax |
| Runnable system needs only Java, PostgreSQL/SQL and Docker | ✅ `compose.yaml` has `db` + `app` only |
| Sample commands and requests match the code | ✅ Steps 4–18 were executed against the running server; outputs are pasted from that run |
| Interview answers are beginner-friendly and correct | ✅ Simple answer, then explanation, then follow-up; terms defined before use |

**One honest caveat:** the Docker image build (`docker compose up --build`) was not executed in the environment that produced this guide, because Docker Hub and Maven Central were unreachable there. The Java code, the SQL schema, the tests and the HTTP behaviour were all verified directly.

### Feature traceability checklist (final)

| Requirement | Architecture | API | Database | Java files | Runnable demonstration | Interview questions |
|---|---|---|---|---|---|---|
| F1 Start session | Upload service owns sessions (5.1) | `POST /uploads` | `upload_sessions` + plan `CHECK` | `UploadService.create`, `UploadRepository.insertSession`, `ChunkPlan` | Step 5 ✅ | Q30, Q31 ✅ |
| F2 Verify chunk | Integrity check before the DB (8.5) | `PUT …/chunks/{i}` + `X-Chunk-Sha256` | `upload_chunks.sha256` | `UploadService.putChunk` | Step 9 ✅ | Q33 ✅ |
| F3 Enforce plan | `ChunkPlan` (5.1) | 400 `CHUNK_INDEX_OUT_OF_RANGE` / `CHUNK_SIZE_MISMATCH` | `octet_length` `CHECK` | `ChunkPlan`, `UploadService.putChunk` | Step 10 ✅ | Q31 ✅ |
| F4 Retry-safe chunks | PK idempotency (7.7 #2) | 201 / 200 / 409 | PK `(upload_id, chunk_index)` | `insertChunkIfAbsent`, `findChunkSha` | Steps 7–8 ✅ | Q34, Q35 ✅ |
| F5 Resume | Progress read (8.4) | `GET /uploads/{id}` | PK index scan | `UploadService.progress`, `ChunkPlan.missingRanges` | Step 6 ✅ | Q32 ✅ |
| F6 Complete once | `FOR UPDATE` + `UNIQUE` (8.6) | `POST …/complete` 201 / 200 | `videos.upload_id UNIQUE` | `UploadService.complete`, `lockSessionExclusive` | Steps 11, 14 ✅ | Q36, Q37 ✅ |
| F7 Wrong file | Whole-file re-hash (7.7 #5) | 422, then 409 | `status FAILED`, `failure_reason` | `UploadService.complete` (`Completion`) | Step 16 ✅ | Q38 ✅ |
| F8 Expire | Lazy expiry with the DB clock | 410, state `EXPIRED` | `expires_at` | `requireAcceptingChunks`, `displayState` | Step 15 ✅ | Q39 ✅ |
| F9 Ownership | 404 for others | 404 `UPLOAD_NOT_FOUND` | `channel_id` FK | `UploadService.owned` | Step 12 ✅ | Q40 ✅ |
