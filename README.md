# GreenNote

**GreenNote is a backend for sharing photo and video notes, built with Java 17 and Spring Boot.** Users can publish notes, follow creators, save posts, reply to comments, and search by title or topic.

[Architecture](#architecture) · [Core features](#core-features) · [Design](#engineering-deep-dives) · [Benchmark](#cache-benchmark) · [Tests](#testing-and-reliability) · [Getting started](#getting-started) · [中文](README.zh-CN.md)

## Engineering highlights

- **Publishing.** The note service uses RocketMQ transactional messages to coordinate metadata writes in MySQL with asynchronous text storage in Cassandra.
- **Two-level caching.** Caffeine serves frequent reads in memory while Redis shares note details across instances. Adding Caffeine improved [median throughput](#cache-benchmark) by **73%** in a single-note cache benchmark.
- **Idempotent likes.** A versioned record tracks each user’s contribution to the totals. In a [concurrency test][concurrent], six workers process 36 deliveries for 12 likes and count each like once.
- **Search indexing.** The search service reads MySQL binlog changes through Canal and updates note and user documents in Elasticsearch.

## Architecture

The backend has [12 Spring Boot applications](docs/local-development.md#services). Spring Cloud Gateway routes requests using Nacos service discovery. Services use OpenFeign for synchronous calls and RocketMQ for background work.

```mermaid
flowchart TB
    G("Gateway · Sa-Token")
    G --> U["Auth · Users · Follows"]
    G --> N["Notes · Comments"]
    G --> S["Search"]
    G --> F["File uploads"]
    U --> DB[("MySQL")]
    N --> DB
    N --> R["Caffeine · Redis"]
    N --> Q{{"RocketMQ"}}
    Q -. note body .-> K["KV · Cassandra"]
    Q -. likes .-> C["Counts · Redis + MySQL"]
    S --> E[("Elasticsearch")]
    F --> M[("MinIO")]
    classDef entry fill:#114538,stroke:#114538,color:#fff
    classDef service fill:#e1f5eb,stroke:#358062,color:#103d31
    classDef store fill:#edf3fc,stroke:#6384ab,color:#193957
    classDef broker fill:#fff1d4,stroke:#b48233,color:#573609
    class G entry
    class U,N,S,F,K,C service
    class DB,R,E,M store
    class Q broker
```

Dotted arrows show asynchronous delivery. [Search indexing](#search-index-synchronization) runs separately.

## Technology stack

| Layer | Technologies |
| --- | --- |
| Application | Java 17, Spring Boot 3.0.2, Spring Cloud 2022.0.0, Spring Cloud Alibaba 2022.0.0.0 |
| API and service discovery | Spring Cloud Gateway, Sa-Token, Nacos, OpenFeign |
| Data and media | MyBatis, MySQL, Cassandra, MinIO |
| Caching and messaging | Caffeine, Redis, Lua, RocketMQ |
| Search and scheduled jobs | Elasticsearch, Canal, XXL-JOB |
| Build and tests | Maven, JUnit 5, Mockito, H2 |

## Core features

| Feature | API behavior |
| --- | --- |
| [Accounts][auth] | Sign in with an email verification code or a password. |
| [Publishing][publish-note] | Attach up to eight photos or one video, add a topic, and switch a published note to private. |
| [Reactions][note-api] | Like, unlike, save, or unsave a note and check the current user’s reaction state. |
| [Discussion][comments] | Post comments, reply to an existing thread, and like individual comments. |
| [Follows][relations] | Follow creators and browse a user’s followers and the accounts they follow. |
| [Search][search] | Search notes by title or topic and filter by type or publication date. |

## Engineering deep dives

### Publishing and storage

The [file service][files] uploads media to MinIO. The client includes those media references in the publish request, and the note service allocates a Snowflake ID.

- **With text**, a [transaction listener][publish] inserts metadata in MySQL and checks the note ID if RocketMQ requests the transaction outcome. The [KV consumer][body] stores the text in Cassandra under a separate UUID.
- **Without text**, the note service inserts metadata directly and skips the Cassandra write.

### Multi-level caching and author identity

The note service checks visibility with the **viewer ID** on every request. It uses the **creator ID** from MySQL to look up the name and avatar shared by all readers.

The [read test][three-readers] follows a public note by user 19 through three requests on one instance. Viewers 24, 31, and 32 all receive user 19’s name and avatar.

```mermaid
sequenceDiagram
    participant N as Note service
    participant L as Caffeine
    participant R as Redis
    participant M as MySQL
    participant U as User service
    Note over N,U: Viewer 24 · Cold read
    N->>L: Look up note (miss)
    N->>R: Look up note (miss)
    N->>M: Load note
    M-->>N: Creator 19
    N->>U: Fetch profile for 19
    U-->>N: Creator name and avatar
    N--)R: Cache completed response
    Note over N,U: Viewer 31 · Redis hit
    N->>R: Read after local miss
    R-->>N: Note by 19
    N--)L: Warm local cache
    Note over N,U: Viewer 32 · Local hit
    N->>L: Look up note ID
    L-->>N: Note by 19
```

- **Cold read.** [`findNoteDetail`][notes] checks visibility, then uses `CompletableFuture` to fetch the profile and optional body concurrently. Only a matching creator profile can enter the cache.
- **Shared cache.** Redis stores successful responses under `note:detail:v2:<id>` with a randomized TTL between 24 and 48 hours. The versioned key isolates entries from earlier releases.
- **Local cache.** A Redis hit asynchronously warms Caffeine. Each instance holds up to 10,000 entries and expires them one hour after each write. [Private-note tests][private-test] check access on all three paths.

### Idempotent message processing

Each user can like a note once, undo that like, and like it again. A retry of an earlier action must leave the latest state intact.

[`NoteLikeService`][state] writes the state, version, and pending flag for each user–note pair in one transaction. It then publishes to RocketMQ with a stable key, `userId:noteId:version`. The [count consumer][counts] locks the pending row and applies `status - counted_status` to both the note and author totals. The two totals and `counted_status` commit together.

```mermaid
flowchart TB
    W["Like or unlike"] --> P["Commit state and version<br/>Mark row pending"]
    P --> Q{{"RocketMQ"}}
    R["Scheduled retry"] -. pending rows .-> Q
    Q --> L["Lock pending row in MySQL"]
    L -->|Stale or complete| X["Skip delivery"]
    L -->|Current version| T["Commit both totals<br/>and counted state"]
    T --> H["Evict cached totals"]
    H --> F["Clear pending flag<br/>if version still matches"]
    classDef db fill:#e1f5eb,stroke:#358062,color:#103d31
    classDef broker fill:#fff1d4,stroke:#b48233,color:#573609
    classDef action fill:#edf3fc,stroke:#6384ab,color:#193957
    class P,L,T,F db
    class Q broker
    class W,R,X,H action
```

**A retry after a commit.** If Redis is unavailable during cache eviction, the row stays pending. On retry, the worker computes `1 - 1 = 0` and can finish eviction without adding another like.

| Delivery | Change to each total | Reason |
| --- | ---: | --- |
| Like, version 1 | +1 | First contribution |
| Retry of version 1 | 0 | Already counted |
| Unlike, version 2 | −1 | Remove the contribution |
| Late copy of version 1 | 0 | Superseded by version 2 |
| Like again, version 3 | +1 | New contribution |

**Recovery.** A [scheduled scan][retry] revisits pending rows after a 30-second delay by default. It can recover a change even if the producer stopped before publishing. This design adds a MySQL write to the request path and lets several quick changes collapse into one net update.

[Conditional write][command] · [Row lock and completion check][projection] · [Retry test][retry-test]

### Search index synchronization

[`CanalSchedule`][canal] consumes changes to `t_note` and `t_user`. When a note changes, its status and visibility determine whether the search service refreshes or removes the Elasticsearch document. A note can become readable by ID before it appears in search.

The [search query][search] gives title matches twice the weight of topic matches. Readers can sort the results by recency, likes, comments, or saves.

## Cache benchmark

A local JMeter experiment compared two ways to read one prewarmed note. Adding Caffeine in front of Redis increased median throughput by **73.0%**.

| Cache configuration | Median requests/s |
| --- | ---: |
| Redis only | 52,192 |
| Caffeine + Redis | **90,315** |

**Method.** Each configuration ran three times with 20 concurrent threads on Java 17, Redis 7.2.7, and JMeter 5.6.3. Each 12-second run contributed a nine-second steady window.

**Scope.** H2 seeded the data and every timed read hit a cache. The measurement excludes the gateway, user RPC, and MySQL. [View all six runs](docs/architecture.md#cache-benchmark).

## Testing and reliability

The regression suite exercises Caffeine and MyBatis with H2 in MySQL mode. It simulates Redis, remote services, and message delivery to control timing and inject failures.

| Regression suite | Passed | Scenarios |
| --- | ---: | --- |
| [Note detail and caching][readtest] | 5/5 | Cross-viewer reads, private notes, old cache keys, unavailable profiles |
| [Like requests][writetest] | 4/4 | Concurrent first likes, repeated requests, rollback, publication retries |
| [Count consumer][replaytest] | 17/17 | Duplicate and reordered deliveries, worker restarts, partial failures |
| **Total** | **26/26** | No external services required |

Run all 26 cases from the repository root with JDK 17 and Maven 3.9.

```bash
mvn -pl GreenNote-note/GreenNote-note-biz,GreenNote-count/GreenNote-count-biz -am \
  -Dtest=NoteDetailTest,NoteLikeServiceTest,CountNoteLikeConsumerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

The [Spring Boot integration suites](docs/local-development.md#tests) use external services and disposable development data.

## Getting started

Use JDK 17 and Maven 3.9. The [root POM](pom.xml) builds all 36 modules without starting the services.

```bash
git clone https://github.com/Evan0571/GreenNote.git
cd GreenNote
mvn -DskipTests package
```

### Run locally

1. Copy [.env.example](.env.example) to `.env`. Supply the required variables to each JVM through its environment or a private IDE run configuration.
2. Prepare the [runtime dependencies](docs/local-development.md#runtime-configuration) and base database schema. Apply the [like migration](docs/like-migration.md) to the existing tables.
3. Start the [service entry points](docs/local-development.md#services), then the gateway on port `8000`. Try the [search and note detail requests](docs/local-development.md#try-the-api).

## Documentation

[Engineering notes](docs/architecture.md) · [Local development](docs/local-development.md) · [Docker Compose example](docs/middleware.md) · [Migration and rollback](docs/like-migration.md)

[three-readers]: GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/impl/NoteDetailTest.java#L92
[concurrent]: GreenNote-count/GreenNote-count-biz/src/test/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumerTest.java#L173
[auth]: GreenNote-auth/src/main/java/com/evan/greennote/auth/service/impl/AuthServiceImpl.java
[relations]: GreenNote-user-relation/GreenNote-user-relation-biz/src/main/java/com/evan/greennote/user/relation/biz/controller/RelationController.java
[files]: GreenNote-oss/GreenNote-oss-biz/src/main/java/com/evan/greennote/search/biz/service/impl/FileServiceImpl.java
[publish-note]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/impl/NoteServiceImpl.java#L102
[notes]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/impl/NoteServiceImpl.java#L278
[note-api]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/controller/NoteController.java
[comments]: GreenNote-comment/GreenNote-comment-biz/src/main/java/com/evan/greennote/comment/biz/controller/CommentController.java
[search]: GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/service/impl/NoteServiceImpl.java#L59
[publish]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/listener/PublishNote2DBLocalTransactionListener.java
[body]: GreenNote-kv/GreenNote-kv-biz/src/main/java/com/evan/greennote/kv/biz/consumer/SaveNoteContentConsumer.java
[private-test]: GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/impl/NoteDetailTest.java#L114
[state]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/NoteLikeService.java#L35
[counts]: GreenNote-count/GreenNote-count-biz/src/main/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumer.java#L29
[retry]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/NoteLikeService.java#L54
[command]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/domain/mapper/NoteLikeCommandMapper.java
[projection]: GreenNote-count/GreenNote-count-biz/src/main/java/com/evan/greennote/count/biz/domain/mapper/LikeProjectionMapper.java
[retry-test]: GreenNote-count/GreenNote-count-biz/src/test/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumerTest.java#L146
[canal]: GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/canal/CanalSchedule.java#L189
[readtest]: GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/impl/NoteDetailTest.java
[writetest]: GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/NoteLikeServiceTest.java
[replaytest]: GreenNote-count/GreenNote-count-biz/src/test/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumerTest.java
