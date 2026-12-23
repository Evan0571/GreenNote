# Optional local containers

[Local development](local-development.md) · [GreenNote](../README.md)

This Compose example runs selected dependencies on loopback ports. It stores development data in `docker-data/`. Changing the local environment file does not reset existing database or service accounts.

1. Copy [.env.example](../.env.example) to `.env` in the repository root. Supply local credentials for the containers you use. Keep these files and the data directory out of Git.
2. Save the YAML below as `docker-compose.middleware.yml` in the root directory. Create the external network once with `docker network create greennote-net`.
3. Validate interpolation with `docker compose -f docker-compose.middleware.yml config --quiet`. Start MySQL first. Initialize the Nacos schema and users, grant the Canal reader access, configure row-based binlogs, and check the app credentials against the containers. Configure Nacos authentication in your local clients.
4. Configure a broker address reachable from the host. For the KV and ID services, provision Cassandra and ZooKeeper separately. The stock Redis container needs extra modules for `R64.*` and `BF.*`. See the [runtime checklist](local-development.md#runtime-configuration).

```bash
docker compose -f docker-compose.middleware.yml up -d mysql
# After database setup, start the other dependencies you need.
docker compose -f docker-compose.middleware.yml up -d
docker compose -f docker-compose.middleware.yml ps
# Stop containers and retain local data.
docker compose -f docker-compose.middleware.yml stop
```

## Compose example

```yaml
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
