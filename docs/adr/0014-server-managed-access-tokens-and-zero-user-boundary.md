---
status: accepted
date: 2027-01-01
---

# ADR-0014：独立服务端托管 `AccessToken`、专属迁移隔离与永不自建用户/RBAC 边界

[ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md)、[ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md) 与 [ADR-0009](./0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md) 确立了「零自建用户/RBAC 表」与独立服务端 `ateng-job-server` 三态无表配置轻鉴权（`NONE` / `STATIC_TOKEN` / `TRUSTED_HEADER`）。但在无前置企业认证网关（未部署 `Nginx + OAuth2 Proxy / Keycloak`）独立运行 `ateng-job-server` 的高频场景下——例如公网只读体验中心、中小团队值班只读与运维操作分离、自动化脚本受限凭据分发——纯环境变量或 YAML 静态配置存在增删吊销必须重启进程、无法观测已有凭据与活跃状态、难做无停机轮换的明显运维短板。经综合评估「纯配置静态多令牌」「独立服务端单表托管 `AccessToken`」与「内置完整用户/角色 RBAC」三条路线后，我们对 [ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md) 与 [ADR-0009](./0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md) 做出以下局部边界修订，并确立五项不可逆契约：

1. **升级独立服务端为五态轻鉴权，新增显式 `ACCESS_TOKEN` 与复合 `TRUSTED_HEADER_OR_ACCESS_TOKEN` 模式（保留 `STATIC_TOKEN` 纯无表兼容）**：
   - `ServerAuthMode` 保留 `NONE`、`STATIC_TOKEN`（纯无表环境变量单令牌）与 `TRUSTED_HEADER`（企业前置网关 SSO），新增第 4 态 **`ACCESS_TOKEN`**（`authMode = "server-access-token"`）与第 5 态 **`TRUSTED_HEADER_OR_ACCESS_TOKEN`**（`authMode = "server-trusted-header-or-access-token"`），支持同一 `ateng-job-server` 实例同时承接「企业 BFF/SSO 网关反代流量」与「直连访问令牌流量」；
   - `ACCESS_TOKEN` 模式复用 [ADR-0009](./0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md) 既有的独立态内存优先「访问令牌解锁页」，强制要求通过环境变量配置引导根令牌（沿用 `ATENG_JOB_SERVER_STATIC_TOKEN`，为空则启动快速失败），确保多副本集群启动一致且永不发生全员吊销后的锁死事故；
   - `TRUSTED_HEADER_OR_ACCESS_TOKEN` 复合模式在启动期强制双守卫 Fail-Fast（`static-token` 与 `trusted-header.shared-secret` 必须同时非空）；请求期按**代理共享密钥头是否存在**实施不可逆分流——只要请求携带了代理共享密钥头（默认 `X-Ateng-Job-Proxy-Secret`，即使为空白），即锁定在 `TRUSTED_HEADER` 分支（密钥不匹配或缺失/空白 `X-Forwarded-User` 均直接返回 `401`，绝不降级重试 `ACCESS_TOKEN`；认证通过后 `canManageAccessTokens` 恒为 `false`，杜绝代理流量越权操作托管令牌）；仅当请求未携带代理共享密钥头时走 `ACCESS_TOKEN` 分支。独立访问（非 `?embed=1`）时前端先发起单次 `GET /bootstrap` 探测，从而同时兼容前置网关全屏免登（`200`）与无代理运维直连切入解锁页（单次 `401` 不重试）；
   - 不再引入 YAML 多令牌列表配置，避免“静态配置令牌 + 数据库可变令牌”并存造成的双真源分裂。
2. **`ateng-job-server` 专属单表与独立可选迁移隔离（纯嵌入式严格零表、零接口、零菜单）**：
   - 仅新增单张服务端全局表 `ateng_job_access_token`，表结构与全部 9 套内置方言（含 `ansi` 及自定义 `SqlDialectProvider` 兜底）的幂等 DDL 物理隔离在 `ateng-job-server` 模块内，使用独立迁移版本账本标识 `SERVER_AUTH_V001`；仅在独立服务端启用 `ACCESS_TOKEN` 或 `TRUSTED_HEADER_OR_ACCESS_TOKEN` 且 `ateng.job.schema.auto-migrate=true` 时自动建表并装配托管令牌存储/服务/REST 控制器，`SchemaDdlExporter` 与 `scripts/export-ddl.sh` 提供可选 `--include-server-auth` 参数供 DBA 单独审批导出；
   - 嵌入式业务应用（`ateng-job-spring-boot-starter`）数据库严格维持 12 张核心调度表不变、不注册任何令牌管理 REST 端点，`/api/v1/bootstrap` 始终返回 `capabilities.accessTokens = false`，侧栏与路由零痕迹；
   - 即便独立 `ateng-job-server` 通过 `?embed=1` 嵌入宿主 `iframe`，嵌入态下同样默认隐藏「访问令牌」菜单，安全凭据管理严格收口在独立访问态。
3. **高熵前缀凭据、哈希唯一索引直查零延迟吊销与低频活跃观测**：
   - 托管 `AccessToken` 使用 `SecureRandom` 生成 256-bit 随机串并附带固定可识别前缀 **`ajk_`**（如 `ajk_<43位Base64URL>`，便于 Git/CI 密钥扫描工具防误提交）；数据库仅持久化前 12 字符公开短前缀 `token_prefix` 与 `SHA-256` 唯一索引 `token_hash`，明文仅在签发响应返回一次且永不再回显；
   - 请求鉴权路径通过 `UNIQUE(token_hash)` 直查数据库（小表唯一索引亚毫秒命中），保障多副本 `ateng-job-server` 集群下一键永久吊销 0 秒全局生效且零缓存失效一致性复杂度；`last_used_at` 采用低频节流更新（至少 5 分钟粒度、失败不阻断鉴权），消除控制台轮询写放大；
   - 允许同一 `principalId` 存在多条 `AccessToken` 以支持无停机密钥轮换，但创建后 `principalId` 不可编辑以保证历史操作审计归因（`updated_by` / `triggered_by`）稳定连续；在线编辑仅作用于展示名称、权限子集、`WorkerGroup` 白名单、过期时间、管理权标志与备注，绝不改变密钥本身；吊销不可恢复并永久保留审计记录（`revoked_at` / `revoked_by`）。
4. **守住全局 6 项 `JobPermission` 零污染与防“层级 RBAC 滑坡”单约束**：
   - 全局 6 项固定语义权限原子（`JobPermission`）保持完全不变，不对嵌入式 Spring Security / Sa-Token 桥接产生任何外溢；
   - 环境变量引导根令牌天然拥有令牌管理权且永不可通过 UI/API 编辑或吊销；数据库托管令牌提供独立布尔位 `canManageTokens`（默认 `false`），**严苛限定仅允许授予持有全部 6 项 `JobPermission` 且 `allowedWorkerGroups` 为空（不限工作组）的全局运维管理员令牌**，并禁止非根令牌管理员吊销或取消当前请求自身令牌的管理权，彻底杜绝受限子管理员可见性、跨组吊销与降权管辖等层级 RBAC 复杂度；
   - `ateng_job_access_token` 为服务端全局表（不挂 `tenant_id`）；代理租户头信任边界严格绑定至**单请求级认证通道**——`HeaderTenantScopeResolver` 仅对经 `TRUSTED_HEADER` 分支认证的请求（及本地开发 `NONE` 模式的 `X-Forwarded-Tenant`）信任 `X-Forwarded-Tenant`，且仅对经 `TRUSTED_HEADER` 认证并具备 `TENANT_ADMIN` 权限的请求读取 `X-Forwarded-Available-Tenants` 作为超管 UI 候选清单；凡经 `ACCESS_TOKEN` 或 `STATIC_TOKEN` 通道认证的请求一律忽略入站代理租户头并固定回落 `TenantScope.DEFAULT`（仅持有 `ateng-job:tenant:admin` 的令牌仍可按控制面既有租户覆盖头规则切换租户），从根源消除无前置网关直连伪造 `X-Forwarded-Tenant` 的越权面。
5. **严守永不演进为内置用户/密码/角色 RBAC 系统的终极红线**：
   - 本次局部修订严格止步于 `ateng-job-server` 单张无用户 `AccessToken` 凭据表；全仓库继续永久拒绝引入用户表、密码哈希登录、角色与菜单权限树、会话/RefreshToken 表、登录防爆破锁定及密码找回等次级 IAM 体系；企业人员账号、组织架构与统一 SSO 登录继续统一交由 `TRUSTED_HEADER` 前置网关或嵌入式宿主鉴权承接。

## Considered Options

- **仅通过 YAML / 环境变量维护静态多令牌配置列表（`static-tokens`）**：已被否决。虽然维持绝对零鉴权表，但每次新增体验令牌、调整权限或吊销离职人员密钥均须修改配置并重启服务，且在控制台缺乏可视状态、过期时间与活跃时间观测；若在引入数据库托管表后同时保留 YAML 静态多令牌列表，则会在控制台内制造“部分只读不可删、部分可编辑”的双真源分裂。
- **内置完整用户、密码登录与角色 RBAC 多表体系**：已被否决。与 [ADR-0001](./0001-product-positioning-and-embedded-first-baseline.md) 的嵌入式极简定位正面冲突，既会向嵌入式场景制造宿主与调度双套账号维护灾难，又会迫使调度平台长期背负密码学安全、会话管理、默认初始口令合规与无止境的企业 LDAP/OIDC/飞书同步诉求。
- **将 `ateng_job_access_token` 纳入核心 `V004` 全局迁移**：已被否决。会导致纯嵌入式业务宿主数据库无故多出 1 张永远不会使用的空鉴权表，违背嵌入式核心表集合极简原则。
- **扩展第 7 项全局权限原子 `ateng-job:token:admin` 或允许受限 `WorkerGroup` 令牌持有 `canManageTokens`**：已被否决。扩张全局 `JobPermission` 枚举会不必要地波及所有嵌入式宿主桥接实现与契约；开放受限工作组令牌充当子管理员则会重新引入层级权限模型与越权治理复杂度。
- **保持四态互斥枚举并在 `ACCESS_TOKEN` 下叠加布尔开关支持可信代理头**：已被否决。布尔开关分散配置真源、在 `NONE`/`STATIC_TOKEN` 下形成非法组合矩阵，且在监控指标与 `/bootstrap.authMode` 中掩盖真实双通道身份；升级为独立第 5 态枚举 `TRUSTED_HEADER_OR_ACCESS_TOKEN` 可保持单一环境变量配置面与清晰的启动双必填 Fail-Fast 契约。

## Consequences

- **对既有 ADR 的显式增量修订**：[ADR-0008](./0008-storage-schema-clock-and-auth-invariants.md) 第 5 项与 [ADR-0009](./0009-dynamic-job-client-dialect-spi-and-isolation-boundaries.md) 第 4 项中的独立服务端三态无表轻鉴权扩展为五态轻鉴权（新增可选单表 `ACCESS_TOKEN` 与复合 `TRUSTED_HEADER_OR_ACCESS_TOKEN` 模式），嵌入式模式零鉴权表与全平台零用户/密码/RBAC 红线继续有效。
- **专属 9 方言 DDL 与 DBA 导出义务**：`ateng-job-server` 须提供覆盖全部 9 套内置方言的 `SERVER_AUTH_V001` 幂等建表脚本并纳入多库集成测试与 `SchemaDdlExporter --include-server-auth` 校验，确保默认单机 `docker-compose.yml` 升级采用 `ACCESS_TOKEN` 时开箱即用。
- **控制台动态挂载与全模式只读可观测性**：`/api/v1/bootstrap` 的 `CapabilitiesView` 扩展 `accessTokens` 标志位驱动「访问令牌」菜单显隐与路由守卫，同时控制台顶栏在所有鉴权模式下补齐只读徽标与受限 `WorkerGroup` 范围提示，不破坏既有嵌入协议与只读权限裁剪契约。
