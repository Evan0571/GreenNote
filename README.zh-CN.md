# GreenNote

[English](README.md) · [系统架构图](README.md#architecture) · [读写流程图](docs/architecture.md) · [本地运行](docs/local-development.md)

GreenNote 是用 Java 17、Spring Boot 3 和 Spring Cloud 构建的图文与视频笔记后端。用户可以发布最多八张图片或一段视频，关注作者、点赞、收藏、评论，并按标题或话题搜索笔记。

## 一篇笔记如何发布、读取和搜索

- **发布**。客户端先把媒体文件上传到 MinIO。笔记服务获取雪花 ID，有正文时通过 RocketMQ 事务消息协调 MySQL 元数据写入和 Cassandra 正文存储。没有正文时，笔记服务直接写入元数据。[发布入口](GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/impl/NoteServiceImpl.java#L102)
- **读取**。笔记服务依次查询 Caffeine 和 Redis。两层缓存都未命中时，先查 MySQL，再并行获取作者资料和可选正文。访问者 ID 用于权限判断，作者 ID 用于获取昵称和头像。[详情查询](GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/impl/NoteServiceImpl.java#L278)
- **点赞**。同一用户对同一笔记的状态变化会生成新版本。计数服务锁定对应记录，计算当前状态与已计数状态的差值，在一个事务内更新笔记点赞数和作者获赞总数。重复投递不会重复累加。[状态写入](GreenNote-note/GreenNote-note-biz/src/main/java/com/evan/greennote/note/biz/service/NoteLikeService.java) · [计数消费](GreenNote-count/GreenNote-count-biz/src/main/java/com/evan/greennote/count/biz/consumer/CountNoteLikeConsumer.java)
- **搜索**。Canal 订阅 MySQL 中笔记与用户表的变更，搜索服务据此维护 Elasticsearch 索引。标题字段的查询权重为话题字段的两倍。[索引同步](GreenNote-search/GreenNote-search-biz/src/main/java/com/evan/greennote/search/canal/CanalSchedule.java)

## 构建与验证

使用 JDK 17 和 Maven 3.9，在项目根目录运行。

```bash
mvn -DskipTests package
mvn -pl GreenNote-note/GreenNote-note-biz,GreenNote-count/GreenNote-count-biz -am \
  -Dtest=NoteDetailTest,NoteLikeServiceTest,CountNoteLikeConsumerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

第一条命令打包项目。第二条命令运行 26 个回归测试，覆盖作者信息、私密笔记权限、并发点赞、重复投递、事务回滚和缓存清理重试。测试使用内存数据库 H2 和模拟的外部依赖。

[独立缓存基准测试](docs/architecture.md#cache-benchmark)在 20 个并发线程、单篇预热笔记、全部命中缓存的条件下，对比了 Redis 和 Caffeine 加 Redis 两种方式。吞吐量中位数分别为每秒 52,192 和 90,315 次请求。测量范围仅限缓存读取，未经过网关、用户 RPC 和 MySQL。

## 本地准备

1. 复制 [.env.example](.env.example) 为本机的 `.env`，按需填写变量。在 IDEA 的本地运行配置或启动进程中加载这些变量。仅创建文件不会自动配置 Java 进程。
2. 准备业务库表和外部依赖。已有数据库请先看[点赞表迁移及回滚步骤](docs/like-migration.md)。仓库中的迁移脚本需要基础表已存在。
3. 按[服务端口与启动入口](docs/local-development.md#services)运行对应服务。网关使用 `8000`，会去除路径的第一段。可先用[搜索请求示例](docs/local-development.md#try-the-api)检查路由。

[中间件 Compose 示例](docs/middleware.md)仅覆盖部分依赖。还需按功能准备 Cassandra、ZooKeeper 和 Redis 对应的扩展。原项目基于图文教程实现，后续围绕缓存中的作者信息与点赞计数一致性补充了代码和测试。
