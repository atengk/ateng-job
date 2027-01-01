# sample-host-integration（企业级宿主权限、多租户与免登 `iframe` 集成示例）

## 场景痛点

将任务调度控制台嵌入已有业务后台时，团队不希望重复维护用户/角色/RBAC 表，也不希望通过第三方 Cookie 或将 Token 写入 `localStorage` 带来跨站与泄露风险，而是需要直接复用宿主 Spring Security 或 Sa-Token 鉴权体系、按部门隔离 `WorkerGroup` 数据域，并通过免登 `iframe` 实现无闪白主题与深链同步。

## 最小启动方式

本示例内置 **Spring Security 零代码软桥接**与 **Sa-Token 自定义 `AtengJobAuthProvider`** 两套完整实现（纯内存账号目录，严守零自建账号表红线），默认端口 `8081`：

```bash
# 1. 先联编单 Jar 控制台静态资源（含 /ateng-job/embed-sdk.js）并打包示例
./mvnw -B -Pbuild-ui -pl ateng-job-ui,samples/sample-host-integration -am package -DskipTests

# 2. Spring Security 零代码软桥接模式（默认）
java -jar samples/sample-host-integration/target/sample-host-integration-1.0.0-SNAPSHOT.jar

# 3. Sa-Token 自定义 SPI 委派模式（含 Bearer + 同源 Cookie 兼容）
java -jar samples/sample-host-integration/target/sample-host-integration-1.0.0-SNAPSHOT.jar --spring.profiles.active=sa-token
```

启动后打开 `http://localhost:8081/host/index.html`，即可在模拟宿主门户中切换账号（`platform-admin`、`orders-operator`、`billing-viewer`）、租户（`tenant-alpha`、`tenant-beta`、`global`）、主题/主色/密度/控制台侧栏模式（`hidden` / `collapsed` / `expanded`）、触发 Token 吊销静默续期与 `?jobPath=` 深链同步。

## 关键集成配置（Spring Security）

> **重要提醒**：Spring Security 默认输出 `X-Frame-Options: DENY`，会阻止合法 `iframe` 嵌入。请在宿主 `SecurityFilterChain` 中显式禁用 `frameOptions`，交由 `AtengJobConsoleSecurityFilter` 输出的 `Content-Security-Policy: frame-ancestors` 精确白名单统一管控：

```java
http.headers(headers -> headers.frameOptions(frame -> frame.disable()));
```

```yaml
ateng:
  job:
    console:
      frame-ancestors:
        - "'self'"
        - "https://portal.example.com" # 严禁配置 * 或 null
      auth:
        spring-security:
          enabled: true
          worker-group-authority-prefix: "ateng-job:group:"
          authority-mappings:
            ROLE_JOB_ADMIN:
              - "*"
            ROLE_JOB_OPS:
              - ateng-job:read
              - ateng-job:execution:trigger
              - ateng-job:execution:cancel
            ROLE_JOB_VIEWER:
              - ateng-job:read
```

## 预期验收结果

- 未携带合法令牌访问 `/ateng-job/api/v1/bootstrap` 返回 `401 UNAUTHORIZED`；
- 控制台首页 `/ateng-job/` 与嵌入脚本 `/ateng-job/embed-sdk.js` 均返回 `Content-Security-Policy: frame-ancestors 'self'` 且无 `X-Frame-Options` 冲突；
- `orders-operator` 仅能查看 `tenant-alpha` 下 `orders` 工作组定义，访问 `billing` 工作组返回 `403 WORKER_GROUP_FORBIDDEN`，新建定义返回 `403 PERMISSION_DENIED`；
- `billing-viewer` 在 `tenant-beta` 下仅具备 `ateng-job:read` 权限，控制台自动隐藏新建、编辑、删除、触发、取消与重跑按钮；
- `platform-admin` 可跨 `tenant-alpha`、`tenant-beta` 与平台级 `global` 租户域自由切换。
