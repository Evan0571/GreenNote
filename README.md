# GreenNote

**GreenNote is a Java 17 backend for sharing photo and video notes.** Users can publish up to eight photos or a video per note, follow creators, reply to comments, and search by title or topic.

[Architecture](#architecture) · [Request flows](docs/architecture.md) · [Build and run](#build-and-run) · [中文说明](README.zh-CN.md)

## Architecture

GreenNote consists of 12 Spring Boot applications. Spring Cloud Gateway routes HTTP requests, Nacos provides service discovery, and services call each other through OpenFeign. The diagram shows the main paths for publishing, reading, and finding a note.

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

Dotted arrows show asynchronous delivery. A separate [Canal consumer][canal] reads MySQL changes and updates Elasticsearch, so a new note can appear in search after it becomes readable by ID.

## Inside a note request

| Operation | How it works | Start in the code |
| --- | --- | --- |
| Publish | The note service gets a Snowflake ID. For notes with text, a RocketMQ transaction coordinates the MySQL metadata insert with a message that carries the body to Cassandra. | [Transaction listener][publish] · [Body consumer][body] |
| Read | The service checks Caffeine, then Redis. On a miss it reads MySQL and fetches the profile and optional body in parallel with `CompletableFuture`. | [`findNoteDetail`][notes] · [Cache sequence](docs/architecture.md#reading-a-note) |
| Like or unlike | The API records a change for one user and note. A background worker updates the two totals displayed on the note and the creator’s profile. | [State change][state] · [Count consumer][counts] |
| Search | An Elasticsearch query gives title matches twice the weight of topic matches. Readers can filter by note type or date and sort by recency, likes, comments, or saves. | [`searchNote`][search] |

### Why two cache levels?

Redis shares note details across instances. Caffeine lets one instance serve repeated reads without a network round trip. A cold read fills Redis asynchronously. A later Redis hit warms that instance’s local cache.

In an **isolated cache benchmark**, median throughput rose from **52,192 to 90,315 requests/s** (about 73%) with Caffeine in front of Redis. All reads hit a single prewarmed note. The benchmark excluded the gateway, user service, and MySQL. [See the setup and all six runs](docs/architecture.md#cache-benchmark).

### How likes stay consistent

Each user contributes either zero or one like to a note. The note service commits the new state and a version in MySQL before publishing to RocketMQ. The count service locks that row and computes `status - counted_status`. It commits the difference to the note and author totals together with the updated `counted_status`.

If a worker restarts after committing a like, the next delivery finds that contribution already recorded. The retry adds zero. [Follow a retry through the system](docs/architecture.md#processing-a-like).

## Build and run

Use **JDK 17** and **Maven 3.9**. The [root POM](pom.xml) pins Spring Boot 3.0.2, Spring Cloud 2022.0.0, and Spring Cloud Alibaba 2022.0.0.0.

```bash
git clone https://github.com/Evan0571/GreenNote.git
cd GreenNote
mvn -DskipTests package
```

Packaging requires no running services. For local development, start with the [service map and API examples](docs/local-development.md). The backend requires external infrastructure and a base schema. Apply the [like migration](docs/like-migration.md) to that schema before starting the services.

## Regression tests

The following **26 tests** exercise author identity and visibility, concurrent requests, message redelivery, and recovery from database or cache failures. They use H2 in MySQL mode and test doubles for external services.

```bash
mvn -pl GreenNote-note/GreenNote-note-biz,GreenNote-count/GreenNote-count-biz -am \
  -Dtest=NoteDetailTest,NoteLikeServiceTest,CountNoteLikeConsumerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

[Note reads][readtest] · [Like requests][writetest] · [Message replay][replaytest] · [Spring Boot integration tests](docs/local-development.md#tests)

## Background

GreenNote began as a guided implementation of a written microservices tutorial. The [engineering notes](docs/architecture.md) cover the subsequent work on author identity, cache behavior, and retry-safe like counts.

[notes]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/impl/NoteServiceImpl.java#L278
[publish]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/listener/PublishNote2DBLocalTransactionListener.java
[body]: GreenNote-kv/GreenNote-kv-biz/src/main/java/com/evan/greennote/kv/biz/consumer/SaveNoteContentConsumer.java
[state]: GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/NoteLikeService.java
[counts]: GreenNote-count/GreenNote-count-biz/src/main/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumer.java
[search]: GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/service/impl/NoteServiceImpl.java#L59
[canal]: GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/canal/CanalSchedule.java
[readtest]: GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/impl/NoteDetailTest.java
[writetest]: GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/NoteLikeServiceTest.java
[replaytest]: GreenNote-count/GreenNote-count-biz/src/test/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumerTest.java
