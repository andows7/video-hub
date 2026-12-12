# Video Hub：10 GiB 短视频分片上传

这是一个可运行的 Spring Boot 3 面试示例，覆盖“大文件分片上传 → RabbitMQ 转码 → 内容审核 → 状态回写 → 分类树缓存 → 统计预计算”的完整链路。技术栈为 MySQL + MyBatis-Plus + Redis + MinIO + RabbitMQ。

## 包结构

```text
com.example.videohub
├── config       MinIO、RabbitMQ、Redis、线程池与配置属性
├── controller   上传、工作流状态、分类树、统计接口
├── dto          请求/响应对象
├── entity       upload_task、upload_part、video 实体
├── exception    业务异常与统一响应
├── mapper       MyBatis-Plus Mapper 与幂等 upsert SQL
├── mq           消息模型、生产者、消费者、Outbox Relay、幂等工具
├── service      上传、工作流、分类缓存、统计预计算、超时清理
└── util         流式 MD5 工具
```

建表脚本位于 `src/main/resources/db/schema.sql`。除题目要求的两张上传表外，还包含合并成功后的 `video` 资产表。

## 启动

要求 JDK 17、Maven 3.9+、Docker Compose。

```bash
docker compose up -d
mvn -DskipTests package
java -jar target/video-hub-1.0.0.jar
```

推荐使用上面的 fat JAR 启动方式。部分 Windows Maven 配置把本地仓库放在包含中文字符的路径下，
`mvn spring-boot:run` 可能错误组装运行时 classpath；打包后的 Spring Boot JAR 已包含全部依赖，
不受本地仓库路径影响。

本项目默认把容器 MySQL 的 `3306` 映射到宿主机 `3307`，避免与本机已有 MySQL 冲突；
Spring Boot 默认连接 `localhost:3307/video_hub`。需要其他端口时设置 `MYSQL_PORT`，并通过
`MYSQL_URL` 同步覆盖应用连接串。

如果 Docker 配置了第三方 registry mirror 并出现 403，请先在 Docker Desktop → Settings → Docker Engine
删除失效或限制地区的镜像源（例如 `docker.1panel.live`），Apply & Restart 后重试。`minio/minio`
已经从 Docker Hub 下架，因此 Compose 默认使用维护中的 MinIO/S3 兼容分支
`pgsty/silo:RELEASE.2026-11-09T00-00-00Z`。四个镜像都可用环境变量覆盖，例如：

```powershell
$env:MYSQL_IMAGE = "your-registry.example.com/library/mysql:8.4"
$env:RABBITMQ_IMAGE = "your-registry.example.com/library/rabbitmq:3.13-management-alpine"
$env:REDIS_IMAGE = "redis:7"
$env:OBJECT_STORAGE_IMAGE = "your-registry.example.com/pgsty/silo:RELEASE.2026-11-09T00-00-00Z"
docker compose up -d
```

MinIO 控制台为 <http://localhost:9001>，默认账号和密码均为 `minioadmin`；RabbitMQ 控制台为 <http://localhost:15672>，默认账号和密码均为 `guest`。应用启动时自动创建 bucket、交换机、队列和绑定。

如果 MySQL Docker volume 是旧版本创建的，初始化 SQL 不会自动重跑，需要手工执行 `src/main/resources/db/schema.sql` 中新增的表和字段。

## 接口示例

初始化（完整文件 MD5 由前端在 Web Worker 中分块计算）：

```bash
curl -X POST http://localhost:8080/api/upload/init \
  -H "Content-Type: application/json" \
  -d '{"fileName":"demo.mp4","fileMd5":"完整文件的32位md5","fileSize":12345678,"contentType":"video/mp4"}'
```

上传分片：

```bash
curl -X POST http://localhost:8080/api/upload/part \
  -F "uploadId=init返回值" -F "partNumber=1" \
  -F "chunkMd5=该分片的32位md5" -F "file=@part-1.bin"
```

查询续传状态与完成合并：

```bash
curl http://localhost:8080/api/upload/status/{uploadId}
curl -X POST http://localhost:8080/api/upload/complete \
  -H "Content-Type: application/json" -d '{"uploadId":"init返回值"}'
```

前端并发建议控制在 3~6 个请求；对 429、502 和网络错误执行最多 3 次指数退避重试，只重传失败分片。后端有界线程池和信号量进一步限制全局 MinIO 并发。

## 完整性与一致性

- 断点续传：`fileMd5 + fileSize` 唯一定位任务；服务重启后从 MySQL 恢复已传分片，Redis 丢失不影响正确性。
- 每片先做流式 MD5 校验，再写 MinIO；完成前校验 `1..N` 连续序号、每片大小和总大小；compose 后用 `statObject` 校验最终大小。
- MinIO/S3 multipart ETag 通常不是完整文件 MD5。若业务必须证明完整文件哈希一致，应在后台异步流式读取合并对象计算 MD5/SHA-256，避免让同步 complete 请求占用连接数分钟。
- 同一分片对象 key 包含 `partNumber + chunkMd5`，DB 用 `(upload_id, part_number)` 唯一键 upsert。并发上传不同版本时，DB 选中的 object key 与 MD5 始终成对。
- `complete` 用 MySQL 条件更新 `UPLOADING -> MERGING` 抢占执行权；外部 compose 不持有数据库事务，最终 `video + task` 在短事务内一起提交。

## 面试官常见追问与标准回答

1. **分片上传中途服务重启怎么办？** 任务和分片状态都已落 MySQL，MinIO 临时对象也独立于应用进程。前端用原文件 MD5 重新调用 init，后端找回同一 `uploadId` 和已传列表，仅上传差集。Redis 只是缓存，重启或丢数据时从 DB 回填。

2. **MinIO 合并 10 GiB 会不会超时？** `composeObject` 是对象存储内部的服务端 copy，不经过应用下载再上传，但仍可能受对象存储负载、SDK、网关和客户端超时影响。演示版同步返回；生产建议 complete 返回 `202 + jobId`，由 MQ/后台任务合并，前端轮询状态，并把 compose 设计成可重试。

3. **如何保证分片顺序？** 不相信请求到达顺序。DB 按 `part_number` 排序，complete 强制检查序号必须严格为 `1..totalParts`，再按这个列表构造 `ComposeSource`。MinIO 按 sources 的列表顺序拼接。

4. **为什么不只用 Redis 记录分片？** Redis 可能重启、淘汰或发生主从切换，不能单独承担上传事实。MySQL 唯一键提供持久化与幂等，Redis 仅降低热点状态查询压力。Redis 故障时系统应降级到 DB，而不是让 10 GiB 上传前功尽弃。

5. **如何把成功率做到 99%+？** 分片缩小失败重传范围；前后端都有界并发；对可重试网络错误指数退避；接口和 complete 幂等；状态持久化支持跨进程续传；监控分片失败率、compose 延迟、临时对象积压，并用定时任务加 MinIO lifecycle 双重清理。进一步可使用预签名 URL 让客户端直传 MinIO，减轻应用带宽瓶颈。

## 生产化补充

演示代码为了直观让分片经过 Spring Boot。大规模生产环境通常由服务端签发预签名 URL，客户端直传 MinIO，服务端只负责鉴权、任务状态与完成编排；同时应加入用户/租户归属校验、限流、病毒扫描、视频转码工作流、指标告警和对象存储 lifecycle。

## RabbitMQ 异步转码与审核

### 拓扑

| 类型 | 名称 | 路由键/作用 |
|---|---|---|
| DirectExchange | `video.transcode.exchange` | 主业务交换机 |
| Queue | `video.transcode.queue` | `video.transcode`，转码消费 |
| Queue | `video.audit.queue` | `video.audit`，审核消费 |
| DirectExchange | `video.retry.exchange` | 延迟重试交换机 |
| Queue | `video.transcode.retry.queue` | TTL 到期后 DLX 回转码队列 |
| Queue | `video.audit.retry.queue` | TTL 到期后 DLX 回审核队列 |
| DirectExchange | `video.dlx` | 不可恢复失败 |
| Queue | `video.dead.queue` | `video.dead`，人工检查与补偿 |

消息 `VideoTaskMessage` 包含 `videoId、taskId、stage、retryCount、traceId`，不携带视频二进制。主队列、重试队列和 DLQ 都是 durable，消息为 persistent，生产端开启 correlated confirm 和 mandatory return。

上传 complete 的数据库事务会同时写入 `video、video_task、mq_outbox`。Outbox Relay 每 200ms 投递，收到 broker confirm 才标记 `SENT`；进程在 confirm 后、更新 Outbox 前崩溃会产生重复消息，但 Redis `SETNX` 和 DB 状态机让消费结果幂等，这比冒消息丢失风险更安全。

状态机：

```text
PENDING_TRANSCODE -> TRANSCODING -> PENDING_AUDIT -> AUDITING -> COMPLETED
                              \                         \
                               +------ retry ------------+-> FAILED -> DLQ
```

状态查询：

```bash
curl http://localhost:8080/api/video/task/status/{videoId}
```

消费者采用手动 ACK。业务事务和下一阶段 Outbox 成功后 ACK；可恢复失败先 publish 到 TTL 重试队列并等待 confirm，再 ACK 原消息；超过 3 次后 `basicNack(requeue=false)` 进入 DLQ。Redis 幂等值区分短期 `PROCESSING:{token}` 和长期 `DONE`，失败时用 Lua 比较 token 后释放，避免误删另一个消费者的锁。

并发初始配置为 16、最大 64、prefetch 20。模拟服务单次 10ms，理论单机 16 并发可超过 1000 QPS，但真实容量必须以转码服务 RT、CPU、Rabbit 节点、DB 池和 P99 压测为准。同一视频只有上一阶段成功后才创建下一阶段 Outbox，保证阶段顺序；RabbitMQ 多消费者不保证所有视频的全局完成顺序。若要求全局严格顺序，只能单队列单消费者、prefetch=1，会牺牲吞吐。

### RabbitMQ 面试追问

1. **消息积压怎么处理？** 先看 publish rate、deliver/ack rate 和 unacked 数，区分消费者变慢还是流量突增；横向扩消费者、优化慢依赖、提高分区/队列数，必要时降级非核心任务。不能只盲目提高 prefetch，否则大量消息压在消费者内存且故障重投范围变大。
2. **消费顺序如何保证？** 单队列只保证投递顺序，多消费者不能保证完成顺序。本设计保证的是单视频阶段顺序，由状态机和“完成转码后才发审核”实现。严格全局顺序需单消费者；高吞吐下通常按 videoId 分片，每个分片内有序。
3. **RabbitMQ 与 Kafka 如何选？** RabbitMQ 擅长低延迟任务路由、ACK、灵活交换机和短期重试；Kafka 擅长超高吞吐、长时间保留、回放和流处理。转码任务需要细粒度 ACK/DLX，选 RabbitMQ；行为日志和可回放事件流更适合 Kafka。
4. **如何监控消费延迟？** 消息带 createdAt 或通过 Outbox created_at 计算端到端延迟，监控 ready/unacked、最老消息年龄、publish-confirm 延迟、消费 RT、重试率、DLQ 数量，并按 P95/P99 和积压增长率告警。
5. **confirm、持久化和 ACK 是否就绝对不丢？** 还要解决 DB/MQ 双写窗口，所以使用事务 Outbox。普通经典队列 DLX 转发本身也可能失败；高可靠集群可使用 quorum queue 和 at-least-once dead-lettering，同时消费者必须接受至少一次投递并保持幂等。

## Redis 分类树

接口：

```bash
curl http://localhost:8080/api/category/tree
curl -X POST http://localhost:8080/api/category \
  -H "Content-Type: application/json" \
  -d '{"parentId":0,"name":"体育","sort":40,"status":1}'
```

- 热路径读取 `category:tree`，一次 Redis GET 返回整棵树；`category:children:{parentId}` 为局部菜单扩展预先生成。
- 回源不是逐节点查询，而是一次查出启用节点后在 JVM 中 O(n) 组树。代码仍保留递归 SQL 版本，用于现场解释 N+1。
- 空树 `[]` 同样缓存以防穿透；互斥锁防击穿；TTL 为 6 小时加 0~30 分钟随机抖动，降低雪崩概率。
- 增删改先删缓存，事务提交后再次删除并发布失效消息，500ms 后延迟双删，覆盖并发读回填旧值的窗口。MySQL 始终是事实源。
- 整树 JSON 选择 String 是因为读取场景总是完整菜单，一次 GET、序列化简单；Hash 更适合频繁局部更新单节点，但读取整树要 HGETALL 后重新组装，且难以原子切换整棵树。树非常大时可按一级分类拆 key，或 Hash 存扁平节点并在本地组装。

## 统计预计算

`GET /api/stats/overview` 返回当天上传量、当天审核通过量和分类分布。每小时聚合 MySQL，并把总览写入 `stats:overview:{date}` Hash、分类分布写入 `stats:category:{date}` ZSet；同时重算昨天的数据以吸收迟到审核。

预计算让每个请求不再执行 `COUNT/GROUP BY`，代价是最多约 1 小时延迟。Redis 失败时接口降级为实时 DB 聚合；定时任务失败会记录错误并在下一小时自动重算。生产环境应增加连续失败告警和指定日期的手工补算接口。

### Redis 与预计算面试追问

1. **缓存与 DB 一致性怎么保证？** DB 是事实源；写操作使用 Cache Aside，事务提交后失效并延迟双删，再通过发布订阅通知其他实例。它保证最终一致而非强一致；强一致场景应直接读 DB 或引入版本号/CDC。
2. **分类树很大怎么办？** 先压缩字段和测序列化成本，再按一级分类拆 key、分页/懒加载子树；超大树可用 Hash 存扁平节点并在应用本地缓存组装结果，更新时按版本整体切换。
3. **Redis 内存不足如何淘汰？** 业务缓存可配置 `allkeys-lfu` 或 `volatile-ttl`，但幂等 DONE key 和关键状态不应与易淘汰缓存混用，最好分 Redis 集群；同时限制 value 大小、设置 TTL、监控 used_memory 和 eviction。
4. **预计算任务失败如何补偿？** 任务本身幂等，下一周期覆盖重算；监控 `calculatedAt` 新鲜度并告警，提供按日期补算接口。大数据量时用调度平台记录执行实例、分片计算并支持失败分片重跑。
5. **为什么不每次实时聚合？** 随数据量增长，COUNT/GROUP BY 会扫描大量行、竞争数据库资源，报表流量还会放大成本。预计算把成本从“请求数 × 聚合成本”降为“固定周期一次”，换取明确、可接受的数据新鲜度。

## 3 分钟面试讲解稿

“这个模块解决两个读多写少但性能目标很高的问题：分类树要求 10ms 内返回，报表聚合又不能拖垮交易库。

分类树方面，MySQL 是事实源。最直观的递归查询会对每个父节点查一次数据库，形成 N+1，所以真实回源时我一次查出全部启用节点，在内存里用 parentId 分组，O(n) 构建树。构建结果序列化成 JSON 放在 `category:tree`，请求只需要一次 Redis GET。这里选择 String 而不是 Hash，是因为运营菜单每次读取的就是整棵树；如果以后树非常大或局部读取很多，再按一级节点拆 key 或改成 Hash。

缓存一致性采用 Cache Aside。分类修改时先删缓存，事务提交后再次删除并发失效通知，再做一次延迟双删，尽量覆盖旧读回填窗口。它是最终一致方案，不假装提供强一致。缓存穿透通过缓存空数组处理，击穿通过短期互斥锁处理，雪崩通过随机 TTL 处理；Redis 故障时一次查询全表在内存组树，保证功能可用。

报表方面，我没有让每个请求实时做 COUNT 和 GROUP BY，而是每小时预计算当天上传量、审核通过量、分类分布，分别放入 Hash 和 ZSet，查询退化成两次 Redis 读取。代价是数据最多延迟约一小时，这是运营报表通常可以接受的。我还会重算昨天的数据来吸收迟到审核，任务失败下一小时幂等重算，并通过 calculatedAt 监控新鲜度。真正的权衡点是：分类缓存用失效换低延迟，报表用可控的数据新鲜度换数据库稳定性；所有缓存都可丢，最终仍能从 MySQL 恢复。”
