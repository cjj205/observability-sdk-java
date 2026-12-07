# 本地 Collector 与存储栈

此 Compose 环境通过 OpenTelemetry Collector 接收并保存 SDK 的三类信号：

```text
SDK → Collector
  ├─ Metric → Prometheus OTLP 接收端 → Thanos Sidecar → Thanos Query
  ├─ Log    → Data Prepper → OpenSearch 索引 a2at-logs-v2
  └─ Trace  → Jaeger 2.23 → OpenSearch 索引 jaeger-*
```

这是单机开发环境。Thanos 对象存储使用本地文件卷。Prometheus 和 OpenSearch 未启用安全认证，所有映射到宿主机的端口仅监听 127.0.0.1；不要把这些地址暴露给不可信网络。部署环境需要配置认证、TLS、备份、数据保留和合适的对象存储。

## 启动存储栈

从仓库根目录进入本目录启动 Compose。PowerShell、WSL 和 Linux 使用相同的 Docker Compose 命令。

```powershell
cd deploy/local-storage
docker compose up -d
docker compose ps
```

| 组件 | 本地地址 | 用途 |
|---|---|---|
| Collector | 127.0.0.1:14317 gRPC；127.0.0.1:14318 HTTP/Protobuf | SDK OTLP 接收端 |
| Prometheus | http://127.0.0.1:19090 | 指标存储、PromQL、Exemplar API |
| Thanos Query | http://127.0.0.1:11902 | 基于 Prometheus Sidecar 的查询入口 |
| OpenSearch | http://127.0.0.1:19200 | 日志和 Trace 存储 |
| Jaeger UI | http://127.0.0.1:16686 | Trace 搜索和详情 |

Prometheus 保留 48 小时指标。Prometheus、Thanos 对象存储和 OpenSearch 使用命名 Docker 卷；普通 Compose 停止不会清除数据。

## 发送观测数据

要向此 Collector 发送 SDK 示例数据，在仓库根目录设置 OTLP 环境变量并启动示例：

```powershell
$env:OTEL_EXPORTER_OTLP_PROTOCOL = 'grpc'
$env:OTEL_EXPORTER_OTLP_ENDPOINT = 'http://localhost:14317'
$runId = 'a2at-local-storage'
mvn -B -ntp -Pexamples test-compile exec:java '-Dexec.classpathScope=test' '-Dexec.mainClass=net.openan.observability.example.ExtensionsExample' "-Dexec.args=$runId" '-Dexec.cleanupDaemonThreads=false'
```

独立消费者程序和各自的 service.name 见 [consumer-smoke 使用说明](../../consumer-smoke/README.zh-CN.md)。

## 查询已存信号

每次运行使用唯一 run ID，便于过滤数据。以下示例中的 ConsumerSmoke 服务名为 sdk-consumer-storage-check-001。

### 查询指标

通过 PromQL 查询 Prometheus 或 Thanos Query：

```powershell
$promql = 'gen_ai_agent_a2at_task_count_total{service_name="sdk-consumer-storage-check-001"}'
$encoded = [uri]::EscapeDataString($promql)
Invoke-RestMethod "http://127.0.0.1:19090/api/v1/query?query=$encoded"
Invoke-RestMethod "http://127.0.0.1:11902/api/v1/query?query=$encoded"
```

Prometheus OTLP 接收端会将 service.name 资源属性提升为 service_name 标签。Prometheus 计数器序列名以 _total 结尾。

### 查询日志

Data Prepper 会把 SDK 标准 LogRecord EventName 保存为 OpenSearch 字段 eventName；新文档不需要重复的 attributes.event.name 属性。旧记录中仍可能有该属性。按消费者的服务名查询：

```powershell
$body = @{
    size = 20
    query = @{ match_phrase = @{ 'resource.attributes.service.name' = 'sdk-consumer-storage-check-001' } }
} | ConvertTo-Json -Depth 8 -Compress
Invoke-RestMethod -Method Post -ContentType 'application/json' -Body $body -Uri 'http://127.0.0.1:19200/a2at-logs-v2/_search'
```

Jaeger 也将 Trace span 写入 OpenSearch，索引名为 jaeger-*。

### 查询 Trace

打开 Jaeger http://127.0.0.1:16686，按 sdk-consumer-storage-check-001 服务名搜索。打开 Trace 后可检查 Span 树、属性、事件和耗时。

### 从指标跳转到 Trace 的 Exemplar

Prometheus 配置了有界的 Exemplar 缓冲区，最多 100,000 个样本。使用接收 ObservationSpan 的指标重载，或在该 Span 为当前上下文时记录指标；当 Span 被采样后，样本可包含 trace_id、span_id。独立 ConsumerSmoke 示例把 Span 传给了两个 Task 指标。可直接从 Prometheus 查询近期 Exemplar：

```powershell
$end = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
$start = $end - 300
$selector = '{service_name="sdk-consumer-storage-check-001"}'
$query = [uri]::EscapeDataString($selector)
Invoke-RestMethod "http://127.0.0.1:19090/api/v1/query_exemplars?query=$query&start=$start&end=$end"
```

Exemplar 保存在 Prometheus 本地有界缓冲区；Trace 的长期保留和搜索请使用 Jaeger。

## 验证信号已写入存储

PowerShell 脚本会启动 Compose；除非跳过，否则将核心 SDK 安装到本地仓库；随后运行 ConsumerSmoke，并轮询确认 Prometheus 有指标和 Exemplar、OpenSearch 有日志、Jaeger 能查到 Trace 服务与 Trace。脚本会在当前目录写入 verification-report-<run-id>.json，并恢复运行前的 OTLP 环境变量。

```powershell
Set-Location deploy/local-storage
.\verify.ps1 -RunId 'storage-check-001'
```

可选参数：
- RunId：用于标识消费者和验证报告的唯一 ID；默认使用带时间戳的 ID。
- TimeoutSeconds：查询存储的等待时限，默认 180 秒。
- SkipBuild：本地 Maven 仓库已有所需构件时跳过 SDK 安装。
- Shutdown：验证结束后停止 Compose 服务；数据卷仍保留。

Windows 下脚本从 PATH 或默认 WSL 发行版调用 Docker。Linux 下需要 PowerShell 7+、Docker Compose、JDK 17+ 和 Maven。验证报告仅保存在本地并已加入 Git 忽略规则。

## 停止服务与清理数据

普通停止会保留信号数据：

```powershell
cd deploy/local-storage
docker compose down
```

只有明确要删除本地历史数据时才移除所有 Prometheus、Thanos 和 OpenSearch 数据：

```powershell
docker compose down -v
```
