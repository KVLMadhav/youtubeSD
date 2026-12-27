# YouTube System Design: Resumable Video Uploads

[![CI](https://github.com/KVLMadhav/youtubeSD/actions/workflows/ci.yml/badge.svg)](https://github.com/KVLMadhav/youtubeSD/actions/workflows/ci.yml)

A small, runnable backend that demonstrates the hardest part of YouTube's upload path: getting a large video from an unreliable phone connection to the server **intact, exactly once, without restarting from zero**.

Built with **Java 21** (JDK HTTP server + JDBC), **PostgreSQL 16** and **Docker Compose**. No framework, cache, queue or cloud service.

The full learning guide covers requirements, capacity estimates, architecture, API, schema, deep dives, trade-offs, scaling and 55 interview questions. It is in **[GUIDE.md](GUIDE.md)**.

## The feature: Resumable Upload Sessions

1. The client starts a session and declares the file's size and SHA-256. The server chooses the chunk size.
2. The file is sent in numbered chunks, each with its own SHA-256. A damaged chunk is rejected before it reaches the database.
3. Re-sending the same chunk is a harmless retry (`200 ALREADY_RECEIVED`). Different bytes at a stored index are a conflict (`409`).
4. After a disconnect, the client asks which chunks are missing (`["2-3", "5-6"]`) and sends only those.
5. **Complete** checks that every chunk is present, re-hashes the whole file in order, and publishes **exactly one** video, even when called many times at once.
6. Videos stream with HTTP `Range` support (`206 Partial Content`), so players can start fast and seek.

How correctness is enforced:

| Guarantee | Mechanism |
|---|---|
| One chunk per position | `PRIMARY KEY (upload_id, chunk_index)` + `INSERT … ON CONFLICT DO NOTHING` |
| Parallel chunk uploads | `SELECT … FOR SHARE` on the session row |
| One completion, frozen chunk set | `SELECT … FOR UPDATE` on the session row |
| One video per upload | `videos.upload_id UNIQUE` (backstop) |
| Published bytes are what the client had | Per-chunk and whole-file SHA-256 |
| Failures are remembered | `FAILED` status committed before `422` is returned |
| Abandoned uploads stop accepting writes | `expires_at`, checked with the database clock (`410`) |

## Quick start

```bash
git clone https://github.com/KVLMadhav/youtubeSD.git
cd youtubeSD
docker compose up --build -d
curl -s localhost:8080/health        # {"status":"UP","database":"UP"}
```

The complete curl walkthrough is in [GUIDE.md, Part 13](GUIDE.md#part-13--run-verify-and-explore). It covers upload, a lost chunk, resume, retry, conflict, a corrupted chunk, five simultaneous completes, expiry, a wrong file hash, and range playback. Use a macOS/Linux terminal, or Git Bash / WSL on Windows.

Stop with `docker compose down`, or `docker compose down -v` to also delete the data.

## API

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | App and database status |
| `POST` | `/uploads` | Start a session (`X-Channel` header; JSON: `title`, `contentType`, `totalBytes`, `fileSha256`) |
| `PUT` | `/uploads/{id}/chunks/{index}` | Upload one chunk (`X-Chunk-Sha256` header; raw bytes) |
| `GET` | `/uploads/{id}` | Progress and missing chunks, used to resume |
| `POST` | `/uploads/{id}/complete` | Verify and publish (idempotent) |
| `GET` | `/videos/{id}` | Video metadata |
| `GET` | `/videos/{id}/content` | Stream the video; supports `Range` |

Demo channels: `cooking_with_asha`, `travel_ravi`.

## Project layout

```
db/schema.sql                    tables, keys and constraints
src/main/java/learning/youtube/
  Api.java                       HTTP routing, body limits, Range responses
  UploadService.java             the unique feature's rules
  VideoService.java              metadata and byte-range playback
  UploadRepository.java          SQL for sessions and chunks (lock modes)
  VideoRepository.java           SQL for videos
  ChunkPlan.java, ByteRange.java pure arithmetic and Range parsing
  Db.java, Models.java, Failure.java, Main.java
src/test/java/learning/youtube/  12 unit tests + 13 integration tests
```

## Tests

Unit tests run during `docker compose build`. The integration tests need the database and empty the upload tables, so only point them at the demo database:

```bash
docker compose up -d db
TEST_DB_URL=jdbc:postgresql://localhost:5433/youtube mvn test
```

CI runs both suites against PostgreSQL 16 and builds the Docker image on every push.

## Scope

This is a learning project. Video bytes are stored in PostgreSQL to keep the stack to Java + PostgreSQL + Docker; in production they would live in object storage behind a CDN. The project does **not** include transcoding, adaptive streaming, real authentication (the `X-Channel` header is a deliberate shortcut), cleanup of expired sessions, or connection pooling. It has not been load-tested, so it makes no performance claims. GUIDE.md discusses all of these as future design options.
