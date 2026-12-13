# Video Hub：短视频内容管理中台

Video Hub 提供浏览器工作台，以及基于 Spring Boot 3、MySQL、MyBatis-Plus、Redis、MinIO/S3 和 RabbitMQ 的后端接口。工作台可演示上传和审核流程；实际的对象存储上传通过后端 API 完成。两者的区别见[功能边界](#功能边界)。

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

建表脚本位于 `src/main/resources/db/schema.sql`。除上传任务表和分片记录表外，还包含合并成功后的 `video` 资产表。

## 项目启动

前置条件：JDK 17 或更高版本、Maven 3.9+、Docker 与 Docker Compose。先启动 Docker Desktop 或 Docker Engine，然后在项目根目录执行：

1. **启动依赖**。等待 MySQL、Redis、RabbitMQ 和 MinIO/S3 兼容对象存储进入 healthy 状态：

   ```powershell
   docker compose up -d
   docker compose ps
   ```

2. **打包并启动后端**。若 Windows 上已有后端在运行，先在原窗口按 Ctrl+C，再重新打包，避免 JAR 被占用：

   ```powershell
   mvn -DskipTests package
   java -jar target/video-hub-1.0.0.jar
   ```

3. **打开工作台**：[http://localhost:8080/](http://localhost:8080/)。可用以下命令检查两个页面读取接口：

   ```powershell
   curl.exe http://localhost:8080/api/category/tree
   curl.exe http://localhost:8080/api/stats/overview
   ```

默认端口：MySQL `3307`、Redis `6379`、RabbitMQ `5672`（[管理台](http://localhost:15672/)）、对象存储 `9000`（[管理台](http://localhost:9001/)）。Compose 使用 Silo 作为 MinIO/S3 兼容对象存储。默认账号仅供本地开发；应用启动时会初始化 bucket 与 RabbitMQ 拓扑。

- MySQL 宿主端口冲突时，调整 `MYSQL_PORT`，并同步设置应用的 `MYSQL_URL`。首次创建 MySQL 数据卷时会执行 `src/main/resources/db/schema.sql`；已有数据卷不会自动重跑该脚本。
- 依赖启动失败时，先用 `docker compose logs --tail=100` 排查。镜像拉取出现镜像源 403 时，检查 Docker 的镜像加速器配置；可用 `MYSQL_IMAGE`、`REDIS_IMAGE`、`RABBITMQ_IMAGE` 和 `OBJECT_STORAGE_IMAGE` 覆盖镜像。
- 停止后端用 Ctrl+C；停止依赖用 `docker compose down`，保留数据卷。运行测试用 `mvn test`。

## 工作台操作流程

1. **选择视频**：点击「选择本地视频」或拖入文件。页面展示文件名、大小和格式校验结果；空文件、超过 10 GiB 或格式不符合要求时会提示。
2. **上传与续传**：从下拉框选择分类，点击「开始上传」。页面按 5 MiB 计算模拟分片，并显示进度、分片数、速率与剩余时间。点击「暂停」保留当前页面进度，「继续」恢复，也可点击「取消」。
3. **追踪任务**：开始上传后，任务列表会显示生成的演示 videoId、文件名、状态和进度。任务依次经过上传、合并、转码和审核。上传结束后可等待自动流转，或在处理阶段点「推进」；也可点「失败」再点「重试」体验异常流程。
4. **管理分类**：展开或收起分类树；输入名称并选择上级即可新增一级或二级分类。行内可重命名或删除，删除带子节点的分类时会提示确认。分类变更会同步到上传下拉框。
5. **查看概览**：分片模拟完成时上传量增加，审核完成时通过量增加。分类总数随分类操作变化，分类分布图会累计本次页面操作。

## 功能边界

| 功能 | 工作台行为 | 后端行为 |
| --- | --- | --- |
| 分片上传、断点续传、合并 | 前端计时器模拟；视频文件不会传到服务器，暂停进度只在当前页面保留 | 上传 API 接收并校验分片，保存到对象存储；MySQL 记录分片状态并支持续传和合并 |
| 任务跟踪、失败和重试 | 页面内生成 videoId 并模拟状态，不查询或修改 RabbitMQ 任务 | RabbitMQ、Outbox、状态持久化与重试接入真实基础设施；转码和审核处理器仍为模拟实现，没有调用真实编解码或审核服务 |
| 分类管理 | 优先通过 `GET /api/category/tree` 读取；增删改只影响页面内存 | 分类写接口会更新 MySQL 并使 Redis 分类缓存失效 |
| 数据概览 | 用 `GET /api/stats/overview` 初始化，叠加本次页面演示计数 | 后端根据 MySQL 数据聚合并缓存，不计入工作台模拟任务 |

初始化请求失败时，页面用对应的内置数据继续运行，并显示「使用演示数据」。即使显示「服务连接正常」，上传、任务流转和分类写操作也仍是模拟。刷新页面后，这些演示操作会重置，不会写入 MySQL、对象存储或 RabbitMQ。

## 接口示例

初始化（调用方需计算完整文件的 MD5；以下示例中的中文占位值需替换）：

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

## Redis 分类树

接口：

```bash
curl http://localhost:8080/api/category/tree
curl -X POST http://localhost:8080/api/category \
  -H "Content-Type: application/json" \
  -d '{"parentId":0,"name":"体育","sort":40,"status":1}'
```

- 热路径读取 `category:tree`，一次 Redis GET 返回整棵树；`category:children:{parentId}` 为局部菜单扩展预先生成。
- 回源不是逐节点查询，而是一次查出启用节点后在 JVM 中 O(n) 组树。
- 空树 `[]` 同样缓存以防穿透；互斥锁防击穿；TTL 为 6 小时加 0~30 分钟随机抖动，降低雪崩概率。
- 增删改先删缓存，事务提交后再次删除并发布失效消息，500ms 后延迟双删，覆盖并发读回填旧值的窗口。MySQL 始终是事实源。
- 整树 JSON 选择 String 是因为读取场景总是完整菜单，一次 GET、序列化简单；Hash 更适合频繁局部更新单节点，但读取整树要 HGETALL 后重新组装，且难以原子切换整棵树。树非常大时可按一级分类拆 key，或 Hash 存扁平节点并在本地组装。

## 统计预计算

`GET /api/stats/overview` 返回当天上传量、当天审核通过量和分类分布。每小时聚合 MySQL，并把总览写入 `stats:overview:{date}` Hash、分类分布写入 `stats:category:{date}` ZSet；同时重算昨天的数据以吸收迟到审核。

预计算让每个请求不再执行 `COUNT/GROUP BY`，代价是最多约 1 小时延迟。Redis 失败时接口降级为实时 DB 聚合；定时任务失败会记录错误并在下一小时自动重算。生产环境应增加连续失败告警和指定日期的手工补算接口。
