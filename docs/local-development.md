# Local development

[GreenNote](../README.md) · [Request flows](architecture.md) · [中文说明](../README.zh-CN.md)

## Build

Use a JDK 17 installation and Maven 3.9. Run these commands from the repository root.

```bash
java -version
mvn -version
mvn -DskipTests package
```

Check that Maven also reports Java 17. The root [POM](../pom.xml) builds the service modules, API contracts and [shared starters](../GreenNote-framework). Packaging can run without external services.

## Tests

Run the note and count regression tests in isolation.

```bash
mvn -pl GreenNote-note/GreenNote-note-biz,GreenNote-count/GreenNote-count-biz -am \
  -Dtest=NoteDetailTest,NoteLikeServiceTest,CountNoteLikeConsumerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

| Suite | Cases | What runs |
| --- | ---: | --- |
| [NoteDetailTest](../GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/impl/NoteDetailTest.java) | 5 | Real service and Caffeine, in-memory Redis substitute, mocked data access and profile RPC |
| [NoteLikeServiceTest](../GreenNote-note/GreenNote-note-biz/src/test/java/com/evan/greennote/note/biz/service/NoteLikeServiceTest.java) | 4 | MyBatis commands and transactions on H2, captured outgoing messages |
| [CountNoteLikeConsumerTest](../GreenNote-count/GreenNote-count-biz/src/test/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumerTest.java) | 17 | MyBatis counter SQL on H2 with simulated delivery, concurrency, and failure injection |

The other three suites load Spring application contexts. [RedisTests](../GreenNote-auth/src/test/java/com/evan/greennote/auth/RedisTests.java) and [CassandraTests](../GreenNote-kv/GreenNote-kv-biz/src/test/java/com/evan/greennote/kv/biz/CassandraTests.java) write and delete data. [ThreadPoolTaskExecutorTests](../GreenNote-auth/src/test/java/com/evan/greennote/auth/ThreadPoolTaskExecutorTests.java) loads the auth service. Use dedicated development databases, configure auth and KV first, then use `mvn test` for the full suite.

## Runtime configuration

The repository contains backend services. You need an existing base schema, index mappings, and the external services for the features you want to run. The [optional Compose example](middleware.md) covers a subset of these dependencies.

```bash
(umask 077 && cp -n .env.example .env)
```

Fill in only the values you need from [.env.example](../.env.example). Keep credentials in your local environment. Set the variables in each process or a private IntelliJ IDEA run configuration. Docker Compose reads `.env` for interpolation. A Spring Boot process needs the variables explicitly supplied.

| Dependency | Local endpoint | Preparation |
| --- | --- | --- |
| Nacos | `127.0.0.1:8848` | Create namespace ID `greennote` and use `DEFAULT_GROUP`. Match any discovery and config credentials to your installation. |
| MySQL | `127.0.0.1:3306` | Supply the `greennote` tables and apply the [like migration](like-migration.md). Use `GN_DB_*` for MyBatis and separate `GN_DRUID_*` values for the Druid console. |
| Redis | `127.0.0.1:6379` | Set `GN_REDIS_PASSWORD`. Check for `R64.GETBIT` and `R64.SETBIT` for Roaring bitmaps, plus `BF.EXISTS` and `BF.ADD` for Bloom filters. |
| RocketMQ | NameServer `127.0.0.1:9876` | Start a broker reachable from the JVM. Provide the [note topics](../GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/constant/MQConstants.java) and [count topics](../GreenNote-count/GreenNote-count-biz/src/main/java/com/evan/greennote/count/biz/constants/MQConstants.java) used by the selected services. |
| ID generator | ZooKeeper `127.0.0.1:2181` | [Leaf](../GreenNote-distributed-id-generator/GreenNote-distributed-id-generator-biz/src/main/resources/leaf.properties) enables Snowflake and segment IDs. Supply a separate `leaf` database, `leaf_alloc` rows and `GN_LEAF_DB_*`. |
| Cassandra | `127.0.0.1:9042` | Create the `greennote` keyspace and tables for [note](../GreenNote-kv/GreenNote-kv-biz/src/main/java/com/evan/greennote/kv/biz/domain/dataobject/NoteContentDO.java) and [comment](../GreenNote-kv/GreenNote-kv-biz/src/main/java/com/evan/greennote/kv/biz/domain/dataobject/CommentContentDO.java) bodies. |
| MinIO | `127.0.0.1:9000` | Create a `greennote` bucket and set `GN_MINIO_ACCESS_KEY` and `GN_MINIO_SECRET_KEY` for a development account. |
| Email | SMTP over TLS on `465` | Set `GN_MAIL_HOST`, `GN_MAIL_USERNAME` and `GN_MAIL_PASSWORD`. Use a dedicated app password. |
| Elasticsearch and Canal | `9200` and `11111` | Supply the [note](../GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/index/NoteIndex.java) and [user](../GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/index/UserIndex.java) indexes, row-based MySQL binlogs and Canal destination `example`. Set `GN_CANAL_*` and absolute paths for both `GN_SEARCH_*` dictionaries. |
| XXL-JOB | Admin `127.0.0.1:7777` | Configure `GN_XXL_JOB_TOKEN` and the job tables for scheduled reconciliation. Pending like retries run within the note service. |

For manual MyBatis code generation only, put `greennote.db.username` and `greennote.db.password` in `~/.greennote/mbg.properties` with owner-only permissions. This file is unnecessary for a regular build.

## Services

Open the root POM in IntelliJ IDEA and run the linked main classes with the `dev` profile. For the note flow, start the ID generator, KV, user and auth services first, then count and note. Add the services for the features you want to exercise. Start the gateway after the services register in Nacos.

These ports reflect the checked-in development configuration before local overrides. Most services use `src/main/resources/config/` inside the runnable module. The gateway keeps its [routes](../GreenNote-gateway/src/main/resources/application.yml) directly under `resources/`.

| Application | Port | Gateway prefix | Responsibility |
| --- | ---: | --- | --- |
| [Gateway](../GreenNote-gateway/src/main/java/com/evan/greennote/gateway/GreenNoteGatewayApplication.java) | 8000 | Entry point | Routing, login checks, user context |
| [Auth](../GreenNote-auth/src/main/java/com/evan/greennote/auth/GreenNoteAuthApplication.java) | 8088 | `/auth` | Email codes and password login. [Dev](../GreenNote-auth/src/main/resources/config/application-dev.yml) overrides the base port of 8080. |
| [OSS](../GreenNote-oss/GreenNote-oss-biz/src/main/java/com/evan/greennote/search/biz/GreenNoteOssBizApplication.java) | 8081 | `/file` | Media uploads |
| [User](../GreenNote-user/GreenNote-user-biz/src/main/java/com/evan/greennote/user/biz/GreenNoteUserBizApplication.java) | 8082 | `/user` | Accounts and profiles |
| [KV](../GreenNote-kv/GreenNote-kv-biz/src/main/java/com/evan/greennote/kv/biz/GreenNoteKVBizApplication.java) | 8084 | `/kv` | Note and comment bodies |
| [ID generator](../GreenNote-distributed-id-generator/GreenNote-distributed-id-generator-biz/src/main/java/com/evan/greennote/distributed/id/generator/biz/GreenNoteDistributedGeneratorBizApplication.java) | 8085 | Internal | Leaf IDs |
| [Note](../GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/GreenNoteNoteBizApplication.java) | 8086 | `/note` | Publishing, visibility, likes and saves |
| [User relation](../GreenNote-user-relation/GreenNote-user-relation-biz/src/main/java/com/evan/greennote/user/relation/biz/GreenNoteUserRelationBizApplication.java) | 8087 | `/relation` | Following and followers |
| [Count](../GreenNote-count/GreenNote-count-biz/src/main/java/com/evan/greennote/count/biz/GreenNoteCountBizApplication.java) | 8090 | `/count` | Note and user totals |
| [Data alignment](../GreenNote-data-align/src/main/java/com/evan/greennote/data/align/GreenNoteDataAlignApplication.java) | 8091 | Internal | Scheduled recounts and index refreshes |
| [Search](../GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/GreenNoteSearchApplication.java) | 8092 | `/search` | Search and index synchronization |
| [Comment](../GreenNote-comment/GreenNote-comment-biz/src/main/java/com/evan/greennote/comment/biz/GreenNoteCommentBizApplication.java) | 8093 | `/comment` | Comments and replies |

## Try the API

The gateway strips the first path segment. For example, `POST /search/search/note` reaches [`POST /search/note`](../GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/controller/NoteController.java) in the search service. The [login filter](../GreenNote-gateway/src/main/java/com/evan/greennote/gateway/auth/SaTokenConfigure.java) allows search requests without a session.

With the gateway and search service running and an index populated, try a title or topic search.

```bash
curl -sS http://127.0.0.1:8000/search/search/note \
  -H 'Content-Type: application/json' \
  -d '{"keyword":"java","pageNo":1}'
```

A successful [page response](../GreenNote-framework/GreenNote-common/src/main/java/com/evan/framework/common/response/PageResponse.java) includes `data`, `pageNo`, `totalCount`, `pageSize`, and `totalPage`.

For [note detail](../GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/controller/NoteController.java), obtain a development session via `POST /auth/login`. The [login request](../GreenNote-auth/src/main/java/com/evan/greennote/auth/model/vo/user/UserLoginReqVO.java) uses `email` and either `type=1` with `code` or `type=2` with `password`. Set `GN_SESSION_TOKEN` locally and replace the example ID with a note visible to that user.

```bash
curl -sS http://127.0.0.1:8000/note/note/detail \
  -H "Authorization: Bearer $GN_SESSION_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"id":101}'
```

Check `data.creatorId`, `data.creatorName` and `data.avatar` against the same author profile across sessions. Note IDs are Java `Long` values. Preserve their integer precision in clients.
