# How a note moves through GreenNote

[GreenNote](../README.md) · [Local development](local-development.md) · [Like migration](like-migration.md)

## Publishing and indexing

A client uploads media through the [file service][file]. The development configuration uses a MinIO bucket named `greennote`. The publish request carries media references. [`publishNote`][publish] validates the media and requests a Snowflake ID from the ID service.

- **With a text body**, the service allocates a content UUID and sends a transactional RocketMQ message. The [local transaction listener][listener] inserts the metadata into MySQL. If the broker asks for the transaction outcome, the listener checks for the note ID. The [KV consumer][body] uses the UUID to [save the body in Cassandra][kv].
- **Without a text body**, the service inserts the metadata directly and emits a note operation event. No Cassandra body lookup is necessary.

Search follows a separate path. [`CanalSchedule`][canal] polls for changes to `t_note` and `t_user`. For a note update, status and visibility determine whether to index or remove the document. [`searchNote`][search] runs a multi-match query over title and topic in Elasticsearch. Publication, text persistence, and indexing can complete at different times.

## Reading a note

The [gateway filter][filter] forwards the signed-in user’s ID. A [request filter][context] makes it available to [`findNoteDetail`][read]. The service needs two IDs for different decisions.

| ID | Source | Purpose |
| --- | --- | --- |
| Viewer | `LoginUserContextHolder` | Decide whether this request may see a private note, including on cache hits. |
| Creator | `NoteDO.creatorId` | Fetch the nickname and avatar shared by readers of the note. |

```mermaid
sequenceDiagram
    participant N as Note service
    participant L as Caffeine
    participant R as Redis
    participant M as MySQL
    participant U as User service
    participant K as KV service
    N->>L: Find by note ID
    alt Local hit
        N->>N: Check visibility for viewer
    else Local miss
        N->>R: Read note detail
        alt Redis hit
            N--)L: Warm local cache
            N->>N: Check visibility for viewer
        else Both caches miss
            N->>M: Load note and creator ID
            N->>N: Check visibility for viewer
            par Profile
                N->>U: Look up creator ID
            and Body, if present
                N->>K: Look up content UUID
            end
            N->>N: Validate profile and assemble response
            N--)R: Cache completed response
        end
    end
```

The local cache holds up to 10,000 entries per process and expires them one hour after writing. Redis stores a successful result under `note:detail:v2:<id>` for a randomized 24 to just under 48 hours. A missing row gets a short-lived Redis marker for 60–119 seconds.

### Viewer and author identity

Consider a public note by user 19. User 24 makes the first request, user 31 hits Redis, and user 32 hits Caffeine on the same instance. All three responses must carry user 19’s ID, name, and avatar. A failed, empty, or mismatched profile lookup stops assembly before the cache write.

The [read tests][readtest] exercise these paths with separate users. They also seed the earlier Redis namespace and check that a fresh lookup ignores it. Restarting all note instances retires the previous in-memory entries.

## Processing a like

The API accepts a target state, either liked (`1`) or unliked (`0`). A repeated HTTP request for the current state returns the existing business error. A repeated delivery of a committed change is safe to process again.

```mermaid
flowchart TB
    A["Like or unlike"] --> B["MySQL · lock user and note pair"]
    B -->|Same state| X["Return existing API error"]
    B -->|State changes| C["Commit state, version and pending flag"]
    C --> D["Evict membership cache"]
    T["Scheduled retry"] -. pending rows .-> D
    D --> Q{{"RocketMQ"}}
    Q --> E["Lock pending row"]
    E -->|Stale or complete| Y["No change"]
    E -->|Current| F["Commit both totals and counted state"]
    F --> H["Evict cached totals"]
    H --> I["Clear pending for this version"]
    classDef db fill:#e1f5eb,stroke:#358062,color:#103d31
    classDef broker fill:#fff1d4,stroke:#b48233,color:#573609
    class B,C,E,F,I db
    class Q broker
```

1. [`NoteLikeService`][writer] uses a [conditional update][command] on a unique `(user_id, note_id)` pair. The same transaction advances `like_version` and sets `count_pending`. The service evicts the user's membership cache and publishes to `LikeUnlikeTopic`. The key `userId:noteId:version` stays stable on retries.
2. [`CountNoteLikeConsumer`][consumer] [locks the pending row][projection] and reads the committed state. Earlier versions cannot undo a later request. The consumer applies `status - counted_status` to both the note and author totals in the same transaction as `counted_status`.
3. After commit, the consumer evicts the `LikeTotal` fields in the two Redis hashes. It clears the pending flag only if the row still has the version it processed. A scheduled scan revisits pending rows, including writes interrupted before message publication. Its default delay is 30 seconds.

The row holds the latest requested state. Several quick changes may collapse into one net update. This keeps storage proportional to the number of user–note pairs. It also puts a MySQL write on the request path and requires the two services to share the relation table.

### A retry after a commit

Suppose a like commits, then Redis becomes unavailable before eviction. The pending flag remains set. A second worker can finish the eviction without adding another like.

| Delivery | Requested state | Previously counted | Change to each total |
| --- | ---: | ---: | ---: |
| Like, version 1 | 1 | 0 | +1 |
| Retry of version 1 | 1 | 1 | 0 |
| Unlike, version 2 | 0 | 1 | −1 |
| Late copy of version 1 | Superseded | 0 | 0 |
| Like again, version 3 | 1 | 0 | +1 |

The [request tests][writetest] cover concurrent first likes and recovery after publication fails. The [consumer tests][replaytest] cover repeated and out-of-order delivery, transaction rollback, worker restart, and a new request arriving during cache eviction.

## Cache benchmark

This separate local JMeter experiment compared two ways to serve one prewarmed note. Each table entry is throughput in requests per second over the steady nine seconds of a 12-second run.

| Lookup path | Run 1 | Run 2 | Run 3 | Median |
| --- | ---: | ---: | ---: | ---: |
| Redis only | 51,845 | 53,577 | 52,192 | **52,192** |
| Caffeine in front of Redis | 92,642 | 90,067 | 90,315 | **90,315** |

The median increased by about 73%. Both modes ran on a Mac with Java 17, Redis 7.2.7, JMeter 5.6.3 and 20 concurrent threads. H2 supplied the initial data. Every timed read hit a cache. The reported numbers cover only this hot-key workload and exclude the gateway, user RPC, and MySQL. The original JMeter plan and raw samples are outside this repository.

[file]: ../GreenNote-oss/GreenNote-oss-biz/src/main/java/com/evan/greennote/search/biz/service/impl/FileServiceImpl.java
[publish]: ../GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/impl/NoteServiceImpl.java#L102
[listener]: ../GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/listener/PublishNote2DBLocalTransactionListener.java
[body]: ../GreenNote-kv/GreenNote-kv-biz/src/main/java/com/evan/greennote/kv/biz/consumer/SaveNoteContentConsumer.java
[kv]: ../GreenNote-kv/GreenNote-kv-biz/src/main/java/com/evan/greennote/kv/biz/service/impl/NoteContentServiceImpl.java
[canal]: ../GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/canal/CanalSchedule.java
[search]: ../GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/service/impl/NoteServiceImpl.java#L59
[filter]: ../GreenNote-gateway/src/main/java/com/evan/greennote/gateway/filter/AddUserId2HeaderFilter.java
[context]: ../GreenNote-framework/GreenNote-spring-boot-starter-biz-user-context/src/main/java/com/evan/framework/biz/context/filter/HeaderUserId2ContextFilter.java
[read]: ../GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/impl/NoteServiceImpl.java#L278
[readtest]: ../GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/impl/NoteDetailTest.java
[writer]: ../GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/NoteLikeService.java
[command]: ../GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/domain/mapper/NoteLikeCommandMapper.java
[projection]: ../GreenNote-count/GreenNote-count-biz/src/main/java/com/evan/greennote/count/biz/domain/mapper/LikeProjectionMapper.java
[consumer]: ../GreenNote-count/GreenNote-count-biz/src/main/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumer.java
[writetest]: ../GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/NoteLikeServiceTest.java
[replaytest]: ../GreenNote-count/GreenNote-count-biz/src/test/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumerTest.java
