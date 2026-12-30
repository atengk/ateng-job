# sample-embedded-quickstart（30 秒零依赖 H2 快启示例）

## 场景痛点

首次评估 `ateng-job` 时，无需安装 MySQL / PostgreSQL / Redis 或独立调度中心进程，仅凭一个 H2 内存库即可在 30 秒内跑通 Cron 定时任务、强类型 DTO JSON Schema 自动推导与 `@Transactional` 同事务延迟任务。

## 最小启动方式

在仓库根目录执行：

```bash
./mvnw -B -pl samples/sample-embedded-quickstart -am package -DskipTests
java -jar samples/sample-embedded-quickstart/target/sample-embedded-quickstart-0.3.0-SNAPSHOT.jar
```

示例启动后自动：
1. 幂等初始化 6 张 `ateng_job_*` 表；
2. 按 DB-Wins 发现并建档 `quickstart-heartbeat`（默认每 30 秒触发，避免终端刷屏）与 `quickstart-order-timeout`（接收 `OrderTimeoutParam` 强类型 `record` DTO）；
3. 为 `OrderTimeoutParam` 自动生成 Draft 2020-12 JSON Schema。

## 验证接口与预期响应

创建订单并投递 2 秒延迟关单任务：

```bash
curl -X POST "http://localhost:8080/demo/orders/ORD-1001?delaySeconds=2"
```

预期返回：

```json
{
  "orderId": "ORD-1001",
  "executionId": "019...",
  "delaySeconds": 2
}
```

等待 2 秒后查询订单状态：

```bash
curl "http://localhost:8080/demo/orders/ORD-1001"
```

预期返回：

```json
{
  "orderId": "ORD-1001",
  "state": "CLOSED"
}
```

查看自动生成的 DTO JSON Schema：

```bash
curl "http://localhost:8080/demo/orders/job-schema"
```

预期返回包含 `"definitionKey": "quickstart-order-timeout"` 与转义 JSON 字符串 `"paramsSchema"`（其内部含 `"$schema": "https://json-schema.org/draft/2020-12/schema"` 与 `"业务订单号"` 描述字段）的响应：

```json
{
  "definitionKey": "quickstart-order-timeout",
  "paramsSchema": "{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"type\":\"object\",\"properties\":{\"orderId\":{\"type\":\"string\",\"description\":\"业务订单号\",\"minLength\":1,\"maxLength\":64},\"reason\":{\"type\":\"string\",\"description\":\"关闭原因\",\"minLength\":1}},\"required\":[\"orderId\",\"reason\"]}"
}
```
