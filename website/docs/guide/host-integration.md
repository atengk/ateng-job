# 宿主权限、独立鉴权与多租户

> **场景痛点**：将调度台嵌入企业已有管理后台时，既不想另建一套用户/RBAC 表造成双重维护，也不想用不安全的本地明文存储；而单独部署 `ateng-job-server` 时，团队同样关心无自建账号表下的登录认证、细粒度权限管控与企业 SSO 网关对接方式。

## 1. 独立部署 vs 嵌入式：认证与权限接入全景图

AtengJob 全形态坚守**零自建账号表与零自建 RBAC 表**原则，所有认证来源最终都在后端 `AdminContextResolver` 统一收敛为标准 `JobPrincipal`（6 项权限原子 + 可选 `allowedWorkerGroups` 数据域）与 `TenantScope`：

```mermaid
flowchart LR
    subgraph Standalone["独立部署 ateng-job-server（五态轻鉴权）"]
        S1["浏览器 / API 调用方"] --> S2{"ATENG_JOB_SERVER_AUTH_MODE"}
        S2 -->|"ACCESS_TOKEN (默认推荐)"| S6["引导根令牌防锁死 +<br/>ateng_job_access_token SHA-256 直查<br/>(免重启签发 / 0 秒吊销 / 5 管理端点)"]
        S2 -->|"TRUSTED_HEADER_OR_ACCESS_TOKEN"| S7["反代共享密钥不可逆分流<br/>(网关嵌入与独立托管令牌双通道并存)"]
        S2 -->|"STATIC_TOKEN (纯无表)"| S3["Bearer 令牌恒定时间比对<br/>(控制台内存令牌解锁)"]
        S2 -->|"TRUSTED_HEADER (企业 SSO)"| S4["Nginx / OAuth2 Proxy / Envoy<br/>X-Forwarded-* + 共享密钥校验"]
        S2 -->|"NONE (仅本地评估)"| S5["开放评估模式<br/>(启动安全告警横幅)"]
    end

    subgraph Embedded["嵌入式 Spring Boot 宿主（严格 12 核心表零新增）"]
        E1["宿主管理后台 / 浏览器"] -->|"单 Jar SPA 或 @atengk/job-embed<br/>(?embed=1 内存态 postMessage)"| E2{"宿主鉴权接入方式"}
        E2 -->|"零代码软桥接"| E3["Spring Security<br/>authority-mappings +<br/>ateng-job:group: 前缀"]
        E2 -->|"自定义 SPI"| E4["AtengJobAuthProvider +<br/>TenantScopeResolver<br/>(Sa-Token / Shiro / 自研 JWT)"]
    end

    S6 --> Core["AdminContextResolver<br/>6 项固定语义权限原子 +<br/>allowedWorkerGroups + TenantScope"]
    S7 --> Core
    S3 --> Core
    S4 --> Core
    S5 --> Core
    E3 --> Core
    E4 --> Core
    Core --> API["控制面 REST / SSE (58 通用 + 5 独立态)<br/>越权返回 RFC 9457 401 / 403"]
```

### 两种部署形态的认证与权限对照

| 关注点 | 独立部署（`ateng-job-server`） | 嵌入式接入业务系统（`ateng-job-spring-boot-starter`） |
| :--- | :--- | :--- |
| **认证由谁完成** | 五态轻鉴权：`ACCESS_TOKEN`（推荐，引导根令牌 + 托管 `ajk_` 令牌）、`TRUSTED_HEADER_OR_ACCESS_TOKEN`（网关嵌入与直连令牌双通道复合模式）、`STATIC_TOKEN`（纯无表）、前置 SSO 网关（`TRUSTED_HEADER`）或 `NONE`（仅评估） | 直接复用宿主业务既有登录态（JWT / Session / Cookie / Sa-Token / Spring Security） |
| **细粒度接口权限怎么接** | `ACCESS_TOKEN` 在控制台「访问令牌」页或 API 按 6 项权限与 `allowedWorkerGroups` 签发/在线编辑/0 秒吊销；`TRUSTED_HEADER` 由网关透传 `X-Forwarded-Permissions` 与 `X-Forwarded-Worker-Groups` | Spring Security 零代码 `authority-mappings` 配置，或实现 `AtengJobAuthProvider` 返回 `JobPrincipal` |
| **浏览器控制台怎么登录** | `ACCESS_TOKEN` / `STATIC_TOKEN` 零 401 噪音直达**访问令牌解锁页**（默认仅存内存闭包，可选 `sessionStorage`；吊销/过期自动回落解锁页）；`TRUSTED_HEADER` 由前置 SSO 网关拦截登录；全模式顶栏自动呈现「只读」与工作组徽标 | 直接复用宿主登录页；跨源或统一门户嵌入使用 `@atengk/job-embed`（或 `/ateng-job/embed-sdk.js`）通过 `postMessage` 内存态注入与续期；全模式顶栏自动呈现「只读」与工作组徽标 |
| **未配置鉴权时的安全提醒** | `NONE` 模式启动输出 `[SECURITY WARNING]` 横幅 | 回落 `AllowAllAtengJobAuthProvider` 时启动输出 `[AtengJob][SECURITY ADVISORY]` 告警 |
| **数据库表影响（零用户/RBAC 红线）** | **永不自建用户/密码/角色表**；`STATIC_TOKEN` / `TRUSTED_HEADER` 零新增表，`ACCESS_TOKEN` 按需附加 1 张专属无用户 `ateng_job_access_token`（`SERVER_AUTH_V001`） | **严格 12 张核心表零新增**（无令牌表、无管理端点、无管理菜单，100% 委派宿主 RBAC） |

> 独立部署的 `Nginx + OAuth2 Proxy` 完整生产配置、共享密钥防绕过规则与 `curl` 验证命令，详见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)。跨库远程执行器使用的 `/internal/worker/*` 机器通道与人机控制台鉴权完全物理隔离（支持按 `WorkerGroup` 绑定的 `HMAC_SHA256` 防重放签名），详见 [零 DB 跨库执行器与 `HttpJobClient`](./remote-worker.md)。

## 2. 零表 6 项固定语义权限原子与数据域隔离

后端控制面统一强制校验以下 6 项权限原子（并通过 `GET /ateng-job/api/v1/bootstrap` 下发至前端驱动按钮显隐）：

| 权限原子 | 授权范围 |
| :--- | :--- |
| `ateng-job:read` | 查看任务与工作流定义、执行/运行历史、修订审计、处理器、节点、DAG 预校验与运行大盘 |
| `ateng-job:log:read` | 查询执行结构化日志与订阅 SSE 实时日志流 |
| `ateng-job:definition:write` | 新建、乐观锁编辑、启停、批量启停、删除与回滚 `JobDefinition` / `WorkflowDefinition` / `ExclusionCalendar` |
| `ateng-job:execution:trigger` | 手动触发任务或工作流、人工重跑、分片续跑与工作流不可变断点续跑 |
| `ateng-job:execution:cancel` | 取消 `PENDING` / `RUNNING` 活跃任务执行或工作流运行实例（含按 `bizKey` 取消） |
| `ateng-job:tenant:admin` | 跨租户切换与管理平台级 `global` 定义域 |

叠加 `JobPrincipal.allowedWorkerGroups` 即可实现**零额外表结构的多部门/业务线数据域隔离**（空集合表示不限；非空时越权访问非授权工作组的任务或执行直接返回 `403 WORKER_GROUP_FORBIDDEN`）。针对可能横跨多个 `WorkerGroup` 的工作流（`WorkflowDefinition` / `WorkflowRevision` / `WorkflowRun`），控制面强制实施**全包含数据域校验**：仅当工作流涉及的全部 `TASK` 节点归属工作组均位于主体的 `allowedWorkerGroups` 白名单内才允许读写、编辑、回滚、触发、取消或断点续跑（分页列表自动按全包含过滤），任何包含白名单外节点的跨组工作流均返回 `403 WORKER_GROUP_FORBIDDEN`。

## 3. 嵌入式接入：Spring Security 零代码软桥接

无需编写任何认证适配器代码，只需在业务应用的 `application.yml` 中将现有角色/权限码映射为上述 6 项权限原子：

```yaml
ateng:
  job:
    console:
      frame-ancestors:
        - "'self'"
        - "https://portal.example.com" # 精确 (scheme, host, port) 白名单，严禁 * 或 null
      auth:
        spring-security:
          enabled: true
          authority-prefix: "" # 可选：匹配前统一剥离或附加前缀
          worker-group-authority-prefix: "ateng-job:group:"
          allow-anonymous: false # 默认严禁未认证访问
          authority-mappings:
            ROLE_JOB_ADMIN:
              - "*"
            ROLE_JOB_OPS:
              - ateng-job:read
              - ateng-job:log:read
              - ateng-job:execution:trigger
              - ateng-job:execution:cancel
            ROLE_JOB_VIEWER:
              - ateng-job:read
```

::: warning 重要避坑：禁用 Spring Security 默认 `X-Frame-Options`
Spring Security 默认输出 `X-Frame-Options: DENY`，会拦截一切合法 `iframe` 嵌入。请在宿主 `SecurityFilterChain` 中显式禁用，交由 `AtengJobConsoleSecurityFilter` 输出的 `Content-Security-Policy: frame-ancestors` 精确白名单统一管控：

```java
http.headers(headers -> headers.frameOptions(frame -> frame.disable()));
```
:::

::: tip 集成避坑：宿主全局 `@RestControllerAdvice` 作用域隔离
`AdminExceptionHandler` 仅作用于 `AdminApiControllerMarker` 控制面端点并以 `@Order(Ordered.HIGHEST_PRECEDENCE + 100)` 压过常规默认优先级切面，但在宿主编写了高优先级无范围全局 `@RestControllerAdvice` 时仍可能改写控制面原生 RFC 9457 `ProblemDetail`（含 `401`/`403` 鉴权与权限码提示），进而影响控制台错误处理。建议统一为业务全局异常切面显式声明 `basePackages`：

```java
@RestControllerAdvice(basePackages = "com.example.biz.web")
public class BusinessExceptionHandler { ... }
```
:::

## 4. 嵌入式接入：Sa-Token / Shiro / 自定义 RBAC SPI

非 Spring Security 宿主只需注册 `AtengJobAuthProvider` Bean（可选覆写 `mode()` 返回展示名，默认 `"custom-spi"`），即可将全部 55 个控制面端点 100% 委派给业务系统鉴权（完整双模式可运行代码见 [samples/sample-host-integration](https://github.com/atengk/ateng-job/tree/main/samples/sample-host-integration)）：

```java
import io.github.atengk.job.admin.security.AtengJobAuthProvider;
import io.github.atengk.job.admin.security.JobPrincipal;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Optional;

@Configuration
public class HostJobSecurityConfig {

    @Bean
    AtengJobAuthProvider saTokenAuthProvider(HostUserService users) {
        return new AtengJobAuthProvider() {
            @Override
            public Optional<JobPrincipal> resolve(jakarta.servlet.http.HttpServletRequest request) {
                if (!StpUtil.isLogin()) {
                    return Optional.empty(); // 控制面响应 401 UNAUTHORIZED
                }
                String userId = StpUtil.getLoginIdAsString();
                return Optional.of(new JobPrincipal(
                        userId,
                        users.findDisplayName(userId),
                        users.resolveJobPermissions(userId),      // Set<JobPermission>
                        users.resolveAllowedWorkerGroups(userId)  // 空集合表示不限工作组
                ));
            }

            @Override
            public String mode() {
                return "sa-token";
            }
        };
    }
}
```

## 5. 多租户接入：`TenantScopeResolver` SPI

未注册 `TenantScopeResolver` Bean 时，控制面处于**零感知单租户模式**（固定 `default` 且控制台自动隐藏租户下拉框）。注册该 Bean 后即激活多租户隔离：

```java
import io.github.atengk.job.admin.security.TenantScopeResolver;
import io.github.atengk.job.core.model.TenantScope;
import org.springframework.context.annotation.Bean;

import java.util.Set;

@Bean
TenantScopeResolver tenantScopeResolver(HostTenantService tenantService) {
    return new TenantScopeResolver() {
        @Override
        public TenantScope resolve(jakarta.servlet.http.HttpServletRequest request, JobPrincipal principal) {
            // 返回当前登录主体所属默认租户（返回 null 时自动回落 TenantScope.DEFAULT）
            String tenantId = tenantService.findTenantIdByUser(principal.userId());
            return TenantScope.of(tenantId);
        }

        @Override
        public Set<String> availableTenants(jakarta.servlet.http.HttpServletRequest request, JobPrincipal principal) {
            // 供持 ateng-job:tenant:admin 权限的平台管理员在控制台下拉切换；
            // 返回空集合时控制面会自动从定义表去重清单补充
            return tenantService.listManagedTenants(principal.userId());
        }
    };
}
```

> **跨租户越权保护**：普通租户用户即使手动伪造请求头 `X-Tenant-Id: other-tenant`，若无 `ateng-job:tenant:admin` 权限，后端也会立即拦截并返回 `403 PERMISSION_DENIED`。

## 6. 独立部署前置网关速览（Nginx / OAuth2 Proxy）

独立运行 `ateng-job-server` 并接入企业 SSO 时，开启 `ATENG_JOB_SERVER_AUTH_MODE=TRUSTED_HEADER` 并在前置网关覆写可信头与共享密钥（关闭代理缓冲护航 SSE）：

```nginx
proxy_set_header X-Forwarded-User $auth_user;
proxy_set_header X-Forwarded-User-Name $auth_email;
proxy_set_header X-Forwarded-Permissions "ateng-job:read,ateng-job:log:read,ateng-job:execution:trigger";
proxy_set_header X-Forwarded-Worker-Groups "orders,billing";
proxy_set_header X-Forwarded-Tenant "default";
proxy_set_header X-Ateng-Job-Proxy-Secret "YOUR_PROXY_SHARED_SECRET_MIN_32_CHARS";
proxy_buffering off;
proxy_read_timeout 3600s;
```

完整部署范例见 [Fat Jar 与鉴权安全](../deploy/fat-jar-and-auth.md)。

## 下一步

- 在 Vue / React / 原生企业门户中通过 `@atengk/job-embed` 实现免登 `iframe` 嵌入、隐藏双侧栏与内存态令牌续期 → [免登 `iframe` 与 `@atengk/job-embed` SDK](./embed-sdk.md)
