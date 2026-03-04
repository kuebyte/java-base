# java-base

[![CI](https://github.com/kuebyte/java-base/actions/workflows/ci.yml/badge.svg)](https://github.com/kuebyte/java-base/actions/workflows/ci.yml)
[![Java](https://img.shields.io/badge/Java-21%20LTS-blue.svg)](https://adoptium.net/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.16-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![Spring Cloud](https://img.shields.io/badge/Spring%20Cloud-2025.0.3-brightgreen.svg)](https://spring.io/projects/spring-cloud)
[![License](https://img.shields.io/badge/License-Apache%202.0-orange.svg)](LICENSE)

面向 **Java 21 LTS + Spring Boot 3.5 + Spring Cloud 2025.0** 微服务体系的独立通用基础设施公共库。通过一份纯净无父依赖的 `base-bom` 与 7 个零业务耦合的 Spring Boot Starter，沉淀核心协议、安全上下文、内网直连 OpenFeign、MyBatis-Plus PostgreSQL、纯 Redisson Redis、分布式发号器与双 Endpoint S3/MinIO 对象存储能力。

---

## 模块架构与依赖拓扑

<p align="center">
  <img src="docs/assets/architecture.png" alt="java-base 模块架构与 Starter 矩阵" width="100%" />
</p>

| 模块 | ArtifactId | 配置前缀 | 核心能力 |
| --- | --- | --- | --- |
| 统一物料清单 | `base-bom` | - | 无 `<parent>` 纯 BOM，统一托管 Spring Cloud `2025.0.3`、SCA `2025.0.0.0`（排除 Druid）、MyBatis-Plus `3.5.19`、Redisson `3.52.0`（排除 Lettuce/Jedis）、AWS SDK v2 `2.61.4`、MapStruct `1.6.3`、SpringDoc `2.8.8` 与 7 个 Starter |
| 核心协议与追踪 | `base-core-starter` | `base.core` | `ApiResponse<T>`、`IErrorCode` / `BusinessException`、含 JSR-303 校验的 `GlobalExceptionHandler`、`@JsonStringId` / `@JsonStringIdList`、`TraceIdFilter`（自动对接 Micrometer Tracing） |
| 安全与上下文 | `base-security-starter` | `base.security` | Nimbus HS256 JWT 签发与验签（强制 ≥32B 密钥）、`UserContextHolder` + `@CurrentUser` 参数解析器、`InternalTokenValidator`（恒定时间比对）、跨虚拟线程/异步池 `ContextPropagatingTaskDecorator` |
| 微服务 RPC | `base-feign-starter` | `base.feign` | OpenFeign + Apache HttpClient 5（禁 3xx 重定向防凭据泄露 + HTTP/SOCKS5 双层绕过系统代理直连内网）、`FeignTraceAndAuthRequestInterceptor` 与 `ApiResponseErrorDecoder` |
| 持久层增强 | `base-mybatis-starter` | `base.mybatis` | PostgreSQL `PaginationInnerInterceptor` + `OptimisticLockerInnerInterceptor`、兼容 Unix 秒 `Long` 与 `Instant` 的 `AuditMetaObjectHandler`、无 `@MappedTypes` 冲突的 `jsonb` / `smallint[]` TypeHandler |
| 缓存与分布式锁 | `base-redis-starter` | `base.redis` | 纯 Redisson（全局 `StringCodec.INSTANCE`，零 Lettuce/Jedis）、外置 `lua/*.lua` `LuaScriptExecutor`（SHA1 缓存 + `NOSCRIPT` 重载 + `RBatch` Pipeline）、`@DistributedLock` AOP 切面与 `RedisRateLimiter` |
| 分布式发号器 | `base-id-starter` | `base.id` | Leaf-Segment 双缓冲与动态步长自适应（`PROPAGATION_REQUIRES_NEW` + PG/标准 SQL 多方言）+ 可选 60 位 Feistel 双射混淆（配置主密钥）+ 63 位正交 Snowflake 自动降级恢复（41+10+10 位、可配 `worker-id`、`ReentrantLock` 无虚拟线程 Pinning） |
| 对象存储 | `base-storage-starter` | `base.storage` | AWS SDK v2 双 Endpoint S3/MinIO 客户端（内网读写 + 外网 SigV4 预签名直传、负长度流式落盘保护、独立超时与自动关闭）及有界 LRU `NoopObjectStorageClient` |

---

## 分布式发号器架构（`base-id-starter`）

<p align="center">
  <img src="docs/assets/id-generator.png" alt="base-id-starter 高可用分布式发号器架构" width="100%" />
</p>

## 设计亮点

- **零传递依赖污染**：BOM 层显式排除 `lettuce-core`、`jedis` 与 `druid-spring-boot-starter`，避免与 Redisson / HikariCP 冲突或拖累无数据库服务。
- **Java 21 虚拟线程友好**：`SnowflakeFallbackGenerator` 采用 `ReentrantLock` + 锁外退避消除 Pinning；`ContextPropagatingTaskDecorator` 自动将 `UserContext` 与 SLF4J MDC 透传至虚拟线程/异步任务。
- **内网 OpenFeign 安全加固**：`BaseFeignAutoConfiguration` 默认关闭 HttpClient 5 重定向以防内部 Token/Authorization 跨跳泄露，并通过 `DefaultRoutePlanner` + `Proxy.NO_PROXY` 双层绕过本机 HTTP/SOCKS5 代理，防止内网连接池复用到代理半关闭 socket 引发 `NoHttpResponseException`。
- **外置 Lua + `evalSha`**：`LuaScriptExecutor` 统一从 `classpath:lua/*.lua` 加载脚本并缓存 SHA1，支持单条与 `RBatch` Pipeline 批量执行，遇 `NOSCRIPT` 自动重载重试。

---

## 快速接入

### 1. 本地编译并安装至 Maven 本地仓库

```bash
git clone https://github.com/kuebyte/java-base.git
cd java-base
./mvnw -B clean test install
```

> 若 IDE（如 IntelliJ IDEA）配置了自定义 Maven `settings.xml` / 本地仓库路径，请通过 `-s <settings.xml>` 安装至同一仓库。

### 2. 在业务仓库中导入 `base-bom` 并按需引入 Starter

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.github.kuebyte</groupId>
            <artifactId>base-bom</artifactId>
            <version>0.1.0</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>io.github.kuebyte</groupId>
        <artifactId>base-core-starter</artifactId>
    </dependency>
    <dependency>
        <groupId>io.github.kuebyte</groupId>
        <artifactId>base-security-starter</artifactId>
    </dependency>
    <dependency>
        <groupId>io.github.kuebyte</groupId>
        <artifactId>base-feign-starter</artifactId>
    </dependency>
</dependencies>
```

### 3. 典型配置示例（`application.yml`）

```yaml
base:
  core:
    global-exception-handler:
      enabled: true
  security:
    jwt:
      secret: ${JWT_SECRET}
      issuer: my-platform
    internal-token: ${INTERNAL_SERVICE_TOKEN}
  feign:
    internal-token: ${INTERNAL_SERVICE_TOKEN}
    disable-redirects: true
    bypass-system-proxy: true
  redis:
    address: redis://127.0.0.1:6379
  mybatis:
    max-page-limit: 1000
  id:
    enabled: true
    obfuscation:
      enabled: true
      secret: ${ID_OBFUSCATION_SECRET}
      bits: 60
    snowflake:
      worker-id: ${ID_WORKER_ID:}
    dynamic-step:
      enabled: true
  storage:
    mode: s3
    internal-endpoint: http://127.0.0.1:9000
    public-endpoint: http://127.0.0.1:9000
    bucket: app-media
```

---

## 环境要求与构建校验

- **JDK**：Java 21 LTS
- **构建工具**：仓库内置 Maven Wrapper（`./mvnw`，锁定 Maven `3.9.9`）

```bash
# 运行全部 9 个模块编译与单元测试
./mvnw -B clean test

# 安装全部 0.1.0 构件到本地 Maven 仓库
./mvnw -B clean test install
```

## License

本项目基于 [Apache License 2.0](LICENSE) 开源。
