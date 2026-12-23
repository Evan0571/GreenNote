# GreenNote

GreenNote 是一个基于 **Spring Boot 3 + Spring Cloud Alibaba** 的微服务后端项目。系统通过 **Nacos** 做注册发现，**Gateway** 统一入口，覆盖认证、用户、笔记、关系、评论、搜索、计数、对象存储等能力。

## 技术栈

- Java 17
- Spring Boot 3.0.2
- Spring Cloud 2022.0.0 / Spring Cloud Alibaba 2022.0.0.0
- MyBatis + MySQL + Druid
- Redis
- RocketMQ
- Elasticsearch + Canal
- MinIO / Aliyun OSS
- Sa-Token

## 项目结构

```text
GreenNote
├── GreenNote-auth                    # 认证服务
├── GreenNote-gateway                 # API 网关
├── GreenNote-user                    # 用户服务（api + biz）
├── GreenNote-note                    # 笔记服务（api + biz）
├── GreenNote-user-relation           # 关注/粉丝关系服务（api + biz）
├── GreenNote-comment                 # 评论服务（api + biz）
├── GreenNote-count                   # 计数服务（api + biz）
├── GreenNote-search                  # 搜索服务（api + biz）
├── GreenNote-oss                     # 文件/对象存储服务（api + biz）
├── GreenNote-kv                      # KV 服务（api + biz）
├── GreenNote-distributed-id-generator# 分布式 ID 服务（api + biz）
├── GreenNote-data-align              # 数据对齐任务服务
└── GreenNote-framework               # 公共模块与自定义 starter
```

## 服务端口（默认）

| 服务 | 端口 |
| --- | --- |
| GreenNote-gateway | 8000 |
| GreenNote-auth | 8080 |
| GreenNote-oss | 8081 |
| GreenNote-user | 8082 |
| GreenNote-kv | 8084 |
| GreenNote-distributed-id-generator | 8085 |
| GreenNote-note | 8086 |
| GreenNote-user-relation | 8087 |
| GreenNote-count | 8090 |
| GreenNote-data-align | 8091 |
| GreenNote-search | 8092 |
| GreenNote-comment | 8093 |

## 网关路由（统一入口）

启动 `GreenNote-gateway` 后，请求前缀如下：

- `/auth/**` → `GreenNote-auth`
- `/user/**` → `GreenNote-user`
- `/note/**` → `GreenNote-note`
- `/relation/**` → `GreenNote-user-relation`
- `/comment/**` → `GreenNote-comment`
- `/search/**` → `GreenNote-search`
- `/count/**` → `GreenNote-count`
- `/file/**` → `GreenNote-oss`
- `/kv/**` → `GreenNote-kv`

---

## 本地中间件

> 建议全部通过 Docker 起，避免本机污染。

| 中间件 | 默认端口 | 用途 |
| --- | --- | --- |
| Nacos | 8848 | 服务注册/配置中心 |
| MySQL | 3306 | 业务主库（`greennote`） |
| Redis | 6379 | 缓存、会话、分布式能力 |
| RocketMQ NameServer/Broker | 9876 / 10911 | 消息队列 |
| Elasticsearch | 9200 | 搜索引擎 |
| Canal Server | 11111 | 订阅 MySQL Binlog 做索引同步 |
| MinIO | 9000 / 9001 | 对象存储 |
| XXL-Job Admin（可选） | 7777 | 数据对齐任务调度 |

---

## 本地环境与凭据

运行服务前，把 [.env.example](.env.example) 复制为本机的 `.env`，只填写要启动的服务所需的变量。用独立的开发账号和新密码。不要在仓库中保存真实配置、日志或包含凭据的终端输出。

```bash
# 在仓库根目录执行，已有的 .env 会保留
(umask 077 && cp -n .env.example .env)
```

- **Spring Boot** 从进程环境读取配置。用 IntelliJ IDEA 时，在对应服务的本地 Run Configuration 中载入 `.env` 或设置环境变量，关闭共享配置。用终端时，先将变量导出到启动服务的进程。仅创建 `.env` 不会自动配置 Java 进程。
- **MySQL、Redis 和 Druid** 使用各自的账号或密码。含数据源的服务从 `GN_DB_PASSWORD` 读取实际数据库密码，不再加载仓库里的加密串。Druid 管理页使用独立的 `GN_DRUID_*` 凭据。Leaf 服务单独连接 `leaf` 库，读取 `GN_LEAF_DB_*`。
- **邮件和搜索** 分别需要 SMTP 服务器、邮箱及专用授权码，以及 Canal 客户端凭据和本机词典文件的绝对路径。模板中的可选变量请在需要时再启用。
- **MyBatis Generator** 仅在手动重新生成 Mapper 时需要额外配置。将下面两个属性填入仓库外的 `~/.greennote/mbg.properties`，限制为本人可读写。常规构建和运行不需要该文件。

```properties
greennote.db.username=
greennote.db.password=
```

## Docker 本地中间件示例

下面的 Compose 片段只将端口发布到本机，供本地调试。Compose 会从项目目录的 `.env` 读取变量。容器启动前需设置示例用到的变量，Nacos 及 Canal 的数据库账号需另行创建和授权。应用配置和容器凭据需相互匹配。已有数据卷的账号不会因为编辑 `.env` 自动更改。

> 此片段未包含业务建表脚本、Cassandra 或 Redis 的 Roaring Bitmap 和 Bloom Filter 扩展。运行涉及这些组件的功能前，还需准备对应的服务与扩展。

### 1）创建 Docker 网络

```bash
docker network create greennote-net
```

### 2）创建 `docker-compose.middleware.yml`

把下面文件保存到仓库根目录（用于本地开发）：

```yaml
version: "3.9"

services:
  mysql:
    image: mysql:8.0
    container_name: greennote-mysql
    restart: unless-stopped
    environment:
      MYSQL_ROOT_PASSWORD: "${GN_MYSQL_ROOT_PASSWORD:?Set GN_MYSQL_ROOT_PASSWORD}"
      MYSQL_DATABASE: greennote
      MYSQL_USER: "${GN_DB_USERNAME:?Set GN_DB_USERNAME}"
      MYSQL_PASSWORD: "${GN_DB_PASSWORD:?Set GN_DB_PASSWORD}"
      TZ: Asia/Shanghai
    ports:
      - "127.0.0.1:3306:3306"
    command:
      --default-authentication-plugin=mysql_native_password
      --character-set-server=utf8mb4
      --collation-server=utf8mb4_unicode_ci
    volumes:
      - ./docker-data/mysql:/var/lib/mysql
    networks:
      - greennote-net

  redis:
    image: redis:7
    container_name: greennote-redis
    restart: unless-stopped
    command: ["redis-server", "--appendonly", "yes", "--requirepass", "${GN_REDIS_PASSWORD:?Set GN_REDIS_PASSWORD}"]
    ports:
      - "127.0.0.1:6379:6379"
    volumes:
      - ./docker-data/redis:/data
    networks:
      - greennote-net

  nacos:
    image: nacos/nacos-server:v2.2.3
    container_name: greennote-nacos
    restart: unless-stopped
    environment:
      - MODE=standalone
      - SPRING_DATASOURCE_PLATFORM=mysql
      - MYSQL_SERVICE_HOST=mysql
      - MYSQL_SERVICE_PORT=3306
      - MYSQL_SERVICE_DB_NAME=nacos
      - MYSQL_SERVICE_USER=${GN_NACOS_DB_USERNAME:?Set GN_NACOS_DB_USERNAME}
      - MYSQL_SERVICE_PASSWORD=${GN_NACOS_DB_PASSWORD:?Set GN_NACOS_DB_PASSWORD}
      - NACOS_AUTH_ENABLE=true
      - NACOS_AUTH_IDENTITY_KEY=${GN_NACOS_IDENTITY_KEY:?Set GN_NACOS_IDENTITY_KEY}
      - NACOS_AUTH_IDENTITY_VALUE=${GN_NACOS_IDENTITY_VALUE:?Set GN_NACOS_IDENTITY_VALUE}
      - NACOS_AUTH_TOKEN=${GN_NACOS_AUTH_TOKEN:?Set GN_NACOS_AUTH_TOKEN}
    ports:
      - "127.0.0.1:8848:8848"
      - "127.0.0.1:9848:9848"
    depends_on:
      - mysql
    networks:
      - greennote-net

  rocketmq-namesrv:
    image: apache/rocketmq:5.1.4
    container_name: greennote-rmq-namesrv
    restart: unless-stopped
    command: sh mqnamesrv
    ports:
      - "127.0.0.1:9876:9876"
    networks:
      - greennote-net

  rocketmq-broker:
    image: apache/rocketmq:5.1.4
    container_name: greennote-rmq-broker
    restart: unless-stopped
    command: sh mqbroker -n rocketmq-namesrv:9876 --enable-proxy
    ports:
      - "127.0.0.1:10911:10911"
      - "127.0.0.1:10909:10909"
    depends_on:
      - rocketmq-namesrv
    networks:
      - greennote-net

  elasticsearch:
    image: elasticsearch:7.17.17
    container_name: greennote-es
    restart: unless-stopped
    environment:
      - discovery.type=single-node
      - ES_JAVA_OPTS=-Xms512m -Xmx512m
      - xpack.security.enabled=false
    ports:
      - "127.0.0.1:9200:9200"
    volumes:
      - ./docker-data/es:/usr/share/elasticsearch/data
    networks:
      - greennote-net

  canal:
    image: canal/canal-server:v1.1.7
    container_name: greennote-canal
    restart: unless-stopped
    ports:
      - "127.0.0.1:11111:11111"
    environment:
      - canal.auto.scan=false
      - canal.destinations=example
      - canal.instance.master.address=mysql:3306
      - canal.instance.dbUsername=${GN_CANAL_DB_USERNAME:?Set GN_CANAL_DB_USERNAME}
      - canal.instance.dbPassword=${GN_CANAL_DB_PASSWORD:?Set GN_CANAL_DB_PASSWORD}
      - canal.instance.filter.regex=greennote\\..*
    depends_on:
      - mysql
    networks:
      - greennote-net

  minio:
    image: minio/minio:latest
    container_name: greennote-minio
    restart: unless-stopped
    environment:
      MINIO_ROOT_USER: "${GN_MINIO_ACCESS_KEY:?Set GN_MINIO_ACCESS_KEY}"
      MINIO_ROOT_PASSWORD: "${GN_MINIO_SECRET_KEY:?Set GN_MINIO_SECRET_KEY}"
    command: server /data --console-address ":9001"
    ports:
      - "127.0.0.1:9000:9000"
      - "127.0.0.1:9001:9001"
    volumes:
      - ./docker-data/minio:/data
    networks:
      - greennote-net

networks:
  greennote-net:
    external: true
```

### 3）启动 / 停止依赖容器

```bash
# 启动
docker compose -f docker-compose.middleware.yml up -d

# 查看状态
docker compose -f docker-compose.middleware.yml ps

# 停止
docker compose -f docker-compose.middleware.yml down
```

### 4）初始化配置建议（第一次启动后）

1. 在 MySQL 中创建业务库表结构（项目 SQL 脚本如果在其他仓库，请先导入）。
2. Nacos 中创建命名空间 `greennote`，并按各服务 `bootstrap.yml` / `application-*.yml` 填入配置。
3. 若启用搜索增量同步，请确认：
   - MySQL 已开启 binlog（ROW 模式）
   - Canal `destination=example`
   - `GreenNote-search` 的 `canal.*` 配置与容器一致。
4. 文件上传默认使用 MinIO，通过环境变量提供本地访问凭据。

---

## 服务配置怎么改

配置文件主要在：

- 大多数服务：`<module>/src/main/resources/config/`
- 网关服务：`GreenNote-gateway/src/main/resources/`

重点检查：

- `spring.datasource.*`（MySQL 地址、账号、密码）
- `spring.data.redis.*`（Redis 地址、密码）
- `spring.cloud.nacos.*`（Nacos 地址与命名空间）
- `rocketmq.name-server`
- `elasticsearch.address`、`canal.*`（搜索服务）
- `storage.minio.*` （对象存储）

---

## 项目构建与启动

### 1）编译

```bash
mvn clean install -DskipTests
```

### 2）推荐启动顺序

1. `GreenNote-distributed-id-generator`
2. `GreenNote-kv`
3. `GreenNote-user`
4. `GreenNote-auth`
5. `GreenNote-note`
6. `GreenNote-user-relation`
7. `GreenNote-comment`
8. `GreenNote-count`
9. `GreenNote-oss`
10. `GreenNote-search`
11. `GreenNote-data-align`（按需）
12. `GreenNote-gateway`

---

## 说明

- 本仓库是后端微服务，不包含前端工程。
- 生产环境请不要直接使用示例密码，建议通过配置中心和密钥管理统一治理。
