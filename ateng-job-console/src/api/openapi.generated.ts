/**
 * 自动生成文件：源自 docs/openapi/ateng-job-admin-v1.json，请勿手工修改。
 * 更新方式：pnpm --dir ateng-job-console run gen:openapi
 */

export interface paths {
    "/bootstrap": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 获取运行时引导配置、主体权限与租户域 */
        get: operations["bootstrap"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/calendars": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 分页查询当前租户及可选平台公共 ExclusionCalendar */
        get: operations["listCalendars"];
        put?: never;
        /** 新建 ExclusionCalendar（写 global 域须 TENANT_ADMIN） */
        post: operations["createCalendar"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/calendars/export": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 导出 ExclusionCalendar 年度节假日批量 JSON */
        get: operations["exportCalendars"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/calendars/import": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 批量导入 ExclusionCalendar JSON（写 global 域须 TENANT_ADMIN） */
        post: operations["importCalendars"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/calendars/{key}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询单个 ExclusionCalendar（默认租户优先回落 global） */
        get: operations["getCalendar"];
        /** 乐观锁更新 ExclusionCalendar 并联动重算受影响启用定义 */
        put: operations["updateCalendar"];
        post?: never;
        /** 删除未被任意 JobDefinition 或 WorkflowDefinition 引用的 ExclusionCalendar */
        delete: operations["deleteCalendar"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/cron/preview": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 按指定时区与可选排除日历预演 6 位 Cron 未来 N 次触发时刻 */
        post: operations["previewCron"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 分页查询 JobDefinition */
        get: operations["listDefinitions"];
        put?: never;
        /** 新建 JobDefinition */
        post: operations["createDefinition"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/batch-disable": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 批量停用 JobDefinition（返回逐项成功与失败明细） */
        post: operations["batchDisableDefinitions"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/batch-enable": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 批量启用 JobDefinition（返回逐项成功与失败明细） */
        post: operations["batchEnableDefinitions"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/{key}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询单个 JobDefinition */
        get: operations["getDefinition"];
        /** 乐观锁更新 JobDefinition */
        put: operations["updateDefinition"];
        post?: never;
        /** 删除无活跃执行且未被工作流引用的 JobDefinition */
        delete: operations["deleteDefinition"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/{key}/disable": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 停用 JobDefinition */
        post: operations["disableDefinition"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/{key}/enable": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 启用 JobDefinition 并重算下次触发时刻 */
        post: operations["enableDefinition"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/{key}/revisions": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 分页查询 JobDefinition 变更修订历史与字段级 Diff */
        get: operations["listDefinitionRevisions"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/{key}/revisions/{revisionNo}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询单条 DefinitionRevision 完整配置快照与字段 Diff */
        get: operations["getDefinitionRevision"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/{key}/revisions/{revisionNo}/rollback": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 基于乐观锁一键追加式回滚 JobDefinition 至历史版本 */
        post: operations["rollbackDefinition"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/{key}/schema": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 获取定义入参 JSON Schema */
        get: operations["getDefinitionSchema"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/definitions/{key}/trigger": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 手动触发一次 JobExecution */
        post: operations["triggerDefinition"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 按多维条件与精确到秒时间窗分页查询执行历史 */
        get: operations["listExecutions"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/cancel-by-biz-key": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 按业务幂等键 (definitionKey + bizKey) 原子取消活跃 JobExecution */
        post: operations["cancelExecutionByBizKey"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/{id}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询单个 JobExecution 详情 */
        get: operations["getExecution"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/{id}/cancel": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 取消活跃 JobExecution */
        post: operations["cancelExecution"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/{id}/children": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询广播父执行实例下的子执行明细与聚合进度统计 */
        get: operations["listExecutionChildren"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/{id}/logs": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 按 (attempt, seq) 游标分页查询执行结构化日志 */
        get: operations["listExecutionLogs"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/{id}/logs/stream": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 原生鉴权 SSE 实时执行日志流（支持 Last-Event-ID 断点续传与终态收口） */
        get: operations["streamExecutionLogs"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/{id}/rerun": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 人工重跑并派生全新不可变 JobExecution */
        post: operations["rerunExecution"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/{id}/resume-failed-shards": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 面向终态动态切片父实例派生全新不可变实例续跑失败/取消分片 */
        post: operations["resumeFailedShards"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/executions/{id}/shards": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 分页筛选查询动态切片父执行实例的实时进度、聚合统计与子分片明细 */
        get: operations["listExecutionShards"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/handlers": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 列出本地与在线节点注册的 JobHandler */
        get: operations["listHandlers"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/logs/search": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 跨 JobExecution 全局全文日志检索（需装配 ES/ClickHouse SearchableJobLogStore，强收口租户与 allowedWorkerGroups） */
        get: operations["searchLogs"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/nodes": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 分页查询集群 WorkerNode 存活、环境元数据与容量（ONLINE 置顶） */
        get: operations["listNodes"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/nodes/offline": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        post?: never;
        /** 批量清理主体数据域内处于 OFFLINE 状态的历史 WorkerNode */
        delete: operations["cleanupOfflineNodes"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/nodes/{nodeId}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询单个 WorkerNode 详情、在途执行与近期执行历史 */
        get: operations["nodeDetail"];
        put?: never;
        post?: never;
        /** 手动删除单个处于 OFFLINE 状态的 WorkerNode（禁止删除 ONLINE 节点） */
        delete: operations["deleteOfflineNode"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/openapi.json": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 导出 OpenAPI 3.1.0 文档 */
        get: operations["openApi"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/overview/metrics": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询大盘聚合 KPI 与时序桶趋势 */
        get: operations["overviewMetrics"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflow-runs": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 分页倒序查询 WorkflowRun 历史（按 allowedWorkerGroups 全包含过滤） */
        get: operations["listWorkflowRuns"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflow-runs/cancel-by-biz-key": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 按活跃业务幂等键 (workflowKey + bizKey) 原子取消 WorkflowRun */
        post: operations["cancelWorkflowRunByBizKey"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflow-runs/{runId}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询单次 WorkflowRun 及全量 WorkflowNodeRun 节点状态详情 */
        get: operations["getWorkflowRunDetail"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflow-runs/{runId}/cancel": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 人工中止指定 WorkflowRun 并级联取消挂起节点与在途子执行 */
        post: operations["cancelWorkflowRun"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflow-runs/{runId}/resume": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 面向终态 WorkflowRun 执行不可变派生式断点续跑 */
        post: operations["resumeWorkflowRun"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 分页检索 WorkflowDefinition（按 allowedWorkerGroups 全包含过滤） */
        get: operations["listWorkflows"];
        put?: never;
        /** 新建 WorkflowDefinition 并同事务记录 CREATE 修订 */
        post: operations["createWorkflow"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows/validate": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 静态预校验工作流 DAG 结构、Kahn 防环、条件引擎与同租户引用 */
        post: operations["validateWorkflowDag"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows/{key}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询单个 WorkflowDefinition 详情（含拓扑与涉及工作组） */
        get: operations["getWorkflow"];
        /** 基于乐观锁更新 WorkflowDefinition 并追加 UPDATE 修订 */
        put: operations["updateWorkflow"];
        post?: never;
        /** 原子删除无活跃运行实例的 WorkflowDefinition */
        delete: operations["deleteWorkflow"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows/{key}/disable": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 停用 WorkflowDefinition 并追加 DISABLE 修订 */
        post: operations["disableWorkflow"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows/{key}/enable": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 启用 WorkflowDefinition、重算下次触发时刻并追加 ENABLE 修订 */
        post: operations["enableWorkflow"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows/{key}/revisions": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 分页查询 WorkflowDefinition 变更修订历史与字段/DAG 联合 Diff */
        get: operations["listWorkflowRevisions"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows/{key}/revisions/{revisionNo}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 查询单条 WorkflowRevision 完整受管配置与拓扑快照及联合 Diff */
        get: operations["getWorkflowRevision"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows/{key}/revisions/{revisionNo}/rollback": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 基于乐观锁一键追加式回滚 WorkflowDefinition 至历史版本 */
        post: operations["rollbackWorkflow"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/workflows/{key}/trigger": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 手动触发一次 WorkflowRun 并固化瞬时 DAG 快照 */
        post: operations["triggerWorkflow"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
}
export type webhooks = Record<string, never>;
export interface components {
    schemas: {
        BatchToggleDefinitionsRequest: {
            definitionKeys?: string[];
        };
        BatchToggleDefinitionsResponse: {
            enabled?: boolean;
            failed?: {
                code?: string;
                definitionKey?: string;
                message?: string;
            }[];
            failedCount?: number;
            succeededCount?: number;
            succeededKeys?: string[];
            total?: number;
        };
        BootstrapResponse: {
            apiPrefix?: string;
            authMode?: string;
            basePath?: string;
            capabilities?: {
                accessTokens?: boolean;
                celExpression?: boolean;
                logSearch?: boolean;
            };
            embedMode?: boolean;
            principal?: {
                allowedWorkerGroups?: string[];
                displayName?: string;
                id?: string;
                permissions?: string[];
            };
            roles?: {
                console?: boolean;
                scheduler?: boolean;
                worker?: boolean;
            };
            serverTimeMs?: number;
            tenantScope?: {
                availableTenants?: string[];
                current?: string;
                globalSupported?: boolean;
                multiTenantEnabled?: boolean;
            };
            version?: string;
        };
        CalendarExportResponse: {
            calendars?: {
                calendarKey?: string;
                description?: string;
                displayName?: string;
                rules?: {
                    excludedDailyWindows?: {
                        end?: string;
                        start?: string;
                    }[];
                    excludedDates?: string[];
                    excludedDaysOfWeek?: string[];
                    excludedRanges?: {
                        end?: string;
                        start?: string;
                    }[];
                };
                zoneId?: string;
            }[];
            exportedAt?: number;
            formatVersion?: string;
            tenantId?: string;
        };
        CancelByBizKeyRequest: {
            bizKey?: string;
            definitionKey?: string;
        };
        CancelByBizKeyResponse: {
            bizKey?: string;
            cancelledBy?: string;
            definitionKey?: string;
            /** @enum {string} */
            result?: "NOT_FOUND" | "CANCELLED_IMMEDIATELY" | "CANCEL_REQUESTED";
            tenantId?: string;
        };
        CancelExecutionResponse: {
            cancelledBy?: string;
            executionId?: string;
            /** @enum {string} */
            result?: "NOT_FOUND" | "CANCELLED_IMMEDIATELY" | "CANCEL_REQUESTED";
        };
        CancelWorkflowRunByBizKeyRequest: {
            bizKey?: string;
            workflowKey?: string;
        };
        CancelWorkflowRunByBizKeyResponse: {
            bizKey?: string;
            operator?: string;
            /** @enum {string} */
            result?: "NOT_FOUND" | "CANCELLED_IMMEDIATELY" | "CANCEL_REQUESTED";
            tenantId?: string;
            workflowKey?: string;
        };
        CancelWorkflowRunResponse: {
            operator?: string;
            /** @enum {string} */
            result?: "NOT_FOUND" | "CANCELLED_IMMEDIATELY" | "CANCEL_REQUESTED";
            runId?: string;
        };
        CleanupOfflineNodesResponse: {
            deletedCount?: number;
            serverTimeMs?: number;
            workerGroup?: string;
        };
        CreateCalendarRequest: {
            calendarKey?: string;
            description?: string;
            displayName?: string;
            global?: boolean;
            rules?: {
                excludedDailyWindows?: {
                    end?: string;
                    start?: string;
                }[];
                excludedDates?: string[];
                excludedDaysOfWeek?: string[];
                excludedRanges?: {
                    end?: string;
                    start?: string;
                }[];
            };
            rulesJson?: string;
            zoneId?: string;
        };
        CreateDefinitionRequest: {
            alertCooldownMs?: number;
            alertFailureThreshold?: number;
            calendarKey?: string;
            defaultParams?: string;
            definitionKey?: string;
            description?: string;
            displayName?: string;
            enabled?: boolean;
            /** @enum {string} */
            executionMode?: "CLUSTER" | "BROADCAST" | "SHARDING";
            failoverMaxRetries?: number;
            handlerName?: string;
            maxConcurrency?: number;
            maxQueueSize?: number;
            maxRetries?: number;
            /** @enum {string} */
            misfirePolicy?: "IGNORE" | "FIRE_ONCE";
            misfireThresholdMs?: number;
            /** @enum {string} */
            overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
            paramsSchema?: string;
            reason?: string;
            retryBackoffMs?: number;
            shardFailFast?: boolean;
            shardMaxConcurrency?: number;
            shardReduceOnPartialFailure?: boolean;
            timeoutMs?: number;
            triggerConfig?: string;
            /** @enum {string} */
            triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
            workerGroup?: string;
        };
        CreateWorkflowRequest: {
            alertCooldownMs?: number;
            alertFailureThreshold?: number;
            calendarKey?: string;
            dag?: {
                edges?: {
                    from?: string;
                    to?: string;
                }[];
                nodes?: {
                    branches?: {
                        expression?: string;
                        /** @enum {string} */
                        expressionType?: "RULE_TREE" | "CEL";
                        name?: string;
                        targetNodeId?: string;
                    }[];
                    continueOnFailure?: boolean;
                    defaultTargetNodeId?: string;
                    definitionKey?: string;
                    delayMs?: number;
                    id?: string;
                    /** @enum {string} */
                    joinPolicy?: "ALL_SUCCESS" | "ALL_ACTIVE_SUCCESS" | "ALL_DONE";
                    /** @enum {string} */
                    matchMode?: "FIRST_MATCH" | "ALL_MATCH";
                    maxRetries?: number;
                    name?: string;
                    paramsTemplate?: string;
                    position?: {
                        x?: number;
                        y?: number;
                    };
                    timeoutMs?: number;
                    /** @enum {string} */
                    type?: "TASK" | "CONDITION" | "DELAY";
                }[];
            };
            dagJson?: string;
            defaultInput?: string;
            description?: string;
            displayName?: string;
            enabled?: boolean;
            /** @enum {string} */
            failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
            maxConcurrency?: number;
            maxQueueSize?: number;
            /** @enum {string} */
            misfirePolicy?: "IGNORE" | "FIRE_ONCE";
            misfireThresholdMs?: number;
            /** @enum {string} */
            overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
            reason?: string;
            triggerConfig?: string;
            /** @enum {string} */
            triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
            workflowKey?: string;
        };
        CronPreviewRequest: {
            calendarKey?: string;
            count?: number;
            expression?: string;
            fromMs?: number;
            zoneId?: string;
        };
        CronPreviewResponse: {
            calendarKey?: string;
            expression?: string;
            nextTimes?: {
                epochMs?: number;
                iso?: string;
            }[];
            truncated?: boolean;
            zoneId?: string;
        };
        DefinitionRevisionDetailResponse: {
            /** @enum {string} */
            action?: "CREATE" | "UPDATE" | "ENABLE" | "DISABLE" | "ROLLBACK";
            createdAt?: number;
            definitionId?: string;
            definitionKey?: string;
            diff?: {
                after?: string;
                before?: string;
                field?: string;
            }[];
            id?: string;
            operator?: string;
            reason?: string;
            revisionNo?: number;
            rollbackFromRevision?: number;
            snapshot?: {
                alertCooldownMs?: number;
                alertFailureThreshold?: number;
                calendarKey?: string;
                defaultParams?: string;
                description?: string;
                displayName?: string;
                enabled?: boolean;
                /** @enum {string} */
                executionMode?: "CLUSTER" | "BROADCAST" | "SHARDING";
                failoverMaxRetries?: number;
                handlerName?: string;
                maxConcurrency?: number;
                maxQueueSize?: number;
                maxRetries?: number;
                /** @enum {string} */
                misfirePolicy?: "IGNORE" | "FIRE_ONCE";
                misfireThresholdMs?: number;
                /** @enum {string} */
                overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
                paramsSchema?: string;
                retryBackoffMs?: number;
                shardFailFast?: boolean;
                shardMaxConcurrency?: number;
                shardReduceOnPartialFailure?: boolean;
                timeoutMs?: number;
                triggerConfig?: string;
                /** @enum {string} */
                triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
                workerGroup?: string;
            };
            tenantId?: string;
        };
        DefinitionRevisionSummaryResponse: {
            /** @enum {string} */
            action?: "CREATE" | "UPDATE" | "ENABLE" | "DISABLE" | "ROLLBACK";
            createdAt?: number;
            definitionId?: string;
            definitionKey?: string;
            diff?: {
                after?: string;
                before?: string;
                field?: string;
            }[];
            id?: string;
            operator?: string;
            reason?: string;
            revisionNo?: number;
            rollbackFromRevision?: number;
            tenantId?: string;
        };
        DefinitionSchemaResponse: {
            defaultParams?: string;
            definitionKey?: string;
            handlerName?: string;
            paramsSchema?: string;
        };
        ExclusionCalendarResponse: {
            calendarKey?: string;
            createdAt?: number;
            description?: string;
            displayName?: string;
            id?: string;
            readOnly?: boolean;
            referencingDefinitionCount?: number;
            rules?: {
                excludedDailyWindows?: {
                    end?: string;
                    start?: string;
                }[];
                excludedDates?: string[];
                excludedDaysOfWeek?: string[];
                excludedRanges?: {
                    end?: string;
                    start?: string;
                }[];
            };
            rulesJson?: string;
            tenantId?: string;
            updatedAt?: number;
            updatedBy?: string;
            version?: number;
            zoneId?: string;
        };
        ExecutionChildrenResponse: {
            cancelled?: number;
            discarded?: number;
            failed?: number;
            items?: {
                active?: boolean;
                attempt?: number;
                bizKey?: string;
                cancelRequested?: boolean;
                createdAt?: number;
                definitionId?: string;
                definitionKey?: string;
                errorCode?: string;
                errorMessage?: string;
                errorStack?: string;
                /** @enum {string} */
                executionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
                failoverAttempts?: number;
                finishedAt?: number;
                handlerName?: string;
                id?: string;
                leaseOwner?: string;
                maxRetries?: number;
                outputJson?: string;
                paramsSnapshot?: string;
                parentExecutionId?: string;
                resultSummary?: string;
                resumedFromExecutionId?: string;
                reusedSnapshot?: boolean;
                rootExecutionId?: string;
                scheduledAt?: number;
                shardIndex?: number;
                shardTotal?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                targetNodeId?: string;
                tenantId?: string;
                traceParent?: string;
                /** @enum {string} */
                triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
                triggeredBy?: string;
                updatedAt?: number;
                workerGroup?: string;
                workflowNodeId?: string;
            }[];
            parentExecutionId?: string;
            /** @enum {string} */
            parentExecutionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
            /** @enum {string} */
            parentStatus?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
            pending?: number;
            running?: number;
            succeeded?: number;
            total?: number;
        };
        ExecutionLogEndEvent: {
            executionId?: string;
            lastAttempt?: number;
            lastSeq?: number;
            /** @enum {string} */
            status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
        };
        ExecutionLogHeartbeatEvent: {
            ts?: number;
        };
        ExecutionLogItemResponse: {
            attempt?: number;
            /** @enum {string} */
            level?: "INFO" | "WARN" | "ERROR" | "SYSTEM";
            message?: string;
            seq?: number;
            ts?: number;
        };
        ExecutionLogPageResponse: {
            afterSeq?: number;
            attempt?: number;
            executionId?: string;
            /** @enum {string} */
            executionStatus?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
            hasMore?: boolean;
            items?: {
                attempt?: number;
                /** @enum {string} */
                level?: "INFO" | "WARN" | "ERROR" | "SYSTEM";
                message?: string;
                seq?: number;
                ts?: number;
            }[];
            latestAttempt?: number;
            limit?: number;
            nextAfterSeq?: number;
            truncated?: boolean;
        };
        ExecutionShardsResponse: {
            cancelled?: number;
            completed?: number;
            discarded?: number;
            failed?: number;
            items?: {
                active?: boolean;
                attempt?: number;
                bizKey?: string;
                cancelRequested?: boolean;
                createdAt?: number;
                definitionId?: string;
                definitionKey?: string;
                errorCode?: string;
                errorMessage?: string;
                errorStack?: string;
                /** @enum {string} */
                executionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
                failoverAttempts?: number;
                finishedAt?: number;
                handlerName?: string;
                id?: string;
                leaseOwner?: string;
                maxRetries?: number;
                outputJson?: string;
                paramsSnapshot?: string;
                parentExecutionId?: string;
                resultSummary?: string;
                resumedFromExecutionId?: string;
                reusedSnapshot?: boolean;
                rootExecutionId?: string;
                scheduledAt?: number;
                shardIndex?: number;
                shardTotal?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                targetNodeId?: string;
                tenantId?: string;
                traceParent?: string;
                /** @enum {string} */
                triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
                triggeredBy?: string;
                updatedAt?: number;
                workerGroup?: string;
                workflowNodeId?: string;
            }[];
            page?: number;
            parentExecutionId?: string;
            /** @enum {string} */
            parentExecutionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
            /** @enum {string} */
            parentStatus?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
            pending?: number;
            progressPercent?: number;
            resumedFromExecutionId?: string;
            running?: number;
            size?: number;
            succeeded?: number;
            total?: number;
            totalShards?: number;
        };
        HandlerSummaryResponse: {
            description?: string;
            displayName?: string;
            handlerName?: string;
            onlineNodeIds?: string[];
            paramsSchema?: string;
            registeredLocally?: boolean;
            workerGroup?: string;
        };
        ImportCalendarsRequest: {
            calendars?: {
                calendarKey?: string;
                description?: string;
                displayName?: string;
                rules?: {
                    excludedDailyWindows?: {
                        end?: string;
                        start?: string;
                    }[];
                    excludedDates?: string[];
                    excludedDaysOfWeek?: string[];
                    excludedRanges?: {
                        end?: string;
                        start?: string;
                    }[];
                };
                zoneId?: string;
            }[];
            global?: boolean;
            overwrite?: boolean;
        };
        ImportCalendarsResponse: {
            created?: number;
            items?: {
                calendarKey?: string;
                createdAt?: number;
                description?: string;
                displayName?: string;
                id?: string;
                readOnly?: boolean;
                referencingDefinitionCount?: number;
                rules?: {
                    excludedDailyWindows?: {
                        end?: string;
                        start?: string;
                    }[];
                    excludedDates?: string[];
                    excludedDaysOfWeek?: string[];
                    excludedRanges?: {
                        end?: string;
                        start?: string;
                    }[];
                };
                rulesJson?: string;
                tenantId?: string;
                updatedAt?: number;
                updatedBy?: string;
                version?: number;
                zoneId?: string;
            }[];
            skipped?: number;
            tenantId?: string;
            total?: number;
            updated?: number;
        };
        JobDefinitionResponse: {
            alertCooldownMs?: number;
            alertFailureThreshold?: number;
            calendarKey?: string;
            consecutiveFailures?: number;
            createdAt?: number;
            defaultParams?: string;
            definitionKey?: string;
            description?: string;
            displayName?: string;
            enabled?: boolean;
            /** @enum {string} */
            executionMode?: "CLUSTER" | "BROADCAST" | "SHARDING";
            failoverMaxRetries?: number;
            groupOnlineWorkerCount?: number;
            handlerName?: string;
            handlerRegistered?: boolean;
            id?: string;
            lastAlertAt?: number;
            lastFireAt?: number;
            maxConcurrency?: number;
            maxQueueSize?: number;
            maxRetries?: number;
            /** @enum {string} */
            misfirePolicy?: "IGNORE" | "FIRE_ONCE";
            misfireThresholdMs?: number;
            nextFireAt?: number;
            onlineWorkerCount?: number;
            /** @enum {string} */
            overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
            paramsSchema?: string;
            retryBackoffMs?: number;
            runningCount?: number;
            shardFailFast?: boolean;
            shardMaxConcurrency?: number;
            shardReduceOnPartialFailure?: boolean;
            /** @enum {string} */
            source?: "CODE" | "CONSOLE" | "API";
            suppressedAlertCount?: number;
            tenantId?: string;
            timeoutMs?: number;
            triggerConfig?: string;
            /** @enum {string} */
            triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
            updatedAt?: number;
            updatedBy?: string;
            version?: number;
            workerGroup?: string;
        };
        JobExecutionResponse: {
            active?: boolean;
            attempt?: number;
            bizKey?: string;
            cancelRequested?: boolean;
            createdAt?: number;
            definitionId?: string;
            definitionKey?: string;
            errorCode?: string;
            errorMessage?: string;
            errorStack?: string;
            /** @enum {string} */
            executionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
            failoverAttempts?: number;
            finishedAt?: number;
            handlerName?: string;
            id?: string;
            leaseOwner?: string;
            maxRetries?: number;
            outputJson?: string;
            paramsSnapshot?: string;
            parentExecutionId?: string;
            resultSummary?: string;
            resumedFromExecutionId?: string;
            reusedSnapshot?: boolean;
            rootExecutionId?: string;
            scheduledAt?: number;
            shardIndex?: number;
            shardTotal?: number;
            startedAt?: number;
            /** @enum {string} */
            status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
            targetNodeId?: string;
            tenantId?: string;
            traceParent?: string;
            /** @enum {string} */
            triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
            triggeredBy?: string;
            updatedAt?: number;
            workerGroup?: string;
            workflowNodeId?: string;
        };
        LogSearchHitResponse: {
            attempt?: number;
            definitionKey?: string;
            executionId?: string;
            /** @enum {string} */
            level?: "INFO" | "WARN" | "ERROR" | "SYSTEM";
            loggedAt?: number;
            message?: string;
            seq?: number;
            tenantId?: string;
            workerGroup?: string;
        };
        OverviewMetricsResponse: {
            avgDurationMs?: number;
            cancelledInWindow?: number;
            disabledDefinitions?: number;
            discardedInWindow?: number;
            enabledDefinitions?: number;
            failedInWindow?: number;
            fromMs?: number;
            offlineNodes?: number;
            onlineNodes?: number;
            pendingActive?: number;
            runningActive?: number;
            succeededInWindow?: number;
            /** @description 有效执行成功率（0.0-1.0）：SUCCEEDED / (SUCCEEDED + FAILED)，不含 CANCELLED 与 DISCARDED；无有效执行样本时返回 1.0 */
            successRate?: number;
            toMs?: number;
            totalDefinitions?: number;
            totalInWindow?: number;
            totalNodeActiveCount?: number;
            totalNodeCapacity?: number;
            trend?: {
                bucketEndMs?: number;
                bucketStartMs?: number;
                cancelled?: number;
                discarded?: number;
                failed?: number;
                succeeded?: number;
                total?: number;
            }[];
            unregisteredDefinitions?: number;
        };
        ProblemDetail: {
            code?: string;
            detail?: string;
            instance?: string;
            requiredPermission?: string;
            status?: number;
            title?: string;
            type?: string;
            workerGroup?: string;
        };
        RerunExecutionRequest: {
            bizKey?: string;
            delayMs?: number;
            params?: unknown;
            scheduledAt?: number;
        };
        RerunExecutionResponse: {
            execution?: {
                active?: boolean;
                attempt?: number;
                bizKey?: string;
                cancelRequested?: boolean;
                createdAt?: number;
                definitionId?: string;
                definitionKey?: string;
                errorCode?: string;
                errorMessage?: string;
                errorStack?: string;
                /** @enum {string} */
                executionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
                failoverAttempts?: number;
                finishedAt?: number;
                handlerName?: string;
                id?: string;
                leaseOwner?: string;
                maxRetries?: number;
                outputJson?: string;
                paramsSnapshot?: string;
                parentExecutionId?: string;
                resultSummary?: string;
                resumedFromExecutionId?: string;
                reusedSnapshot?: boolean;
                rootExecutionId?: string;
                scheduledAt?: number;
                shardIndex?: number;
                shardTotal?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                targetNodeId?: string;
                tenantId?: string;
                traceParent?: string;
                /** @enum {string} */
                triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
                triggeredBy?: string;
                updatedAt?: number;
                workerGroup?: string;
                workflowNodeId?: string;
            };
            sourceExecutionId?: string;
        };
        ResumeShardingExecutionRequest: {
            bizKey?: string;
            delayMs?: number;
            scheduledAt?: number;
        };
        ResumeShardingExecutionResponse: {
            execution?: {
                active?: boolean;
                attempt?: number;
                bizKey?: string;
                cancelRequested?: boolean;
                createdAt?: number;
                definitionId?: string;
                definitionKey?: string;
                errorCode?: string;
                errorMessage?: string;
                errorStack?: string;
                /** @enum {string} */
                executionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
                failoverAttempts?: number;
                finishedAt?: number;
                handlerName?: string;
                id?: string;
                leaseOwner?: string;
                maxRetries?: number;
                outputJson?: string;
                paramsSnapshot?: string;
                parentExecutionId?: string;
                resultSummary?: string;
                resumedFromExecutionId?: string;
                reusedSnapshot?: boolean;
                rootExecutionId?: string;
                scheduledAt?: number;
                shardIndex?: number;
                shardTotal?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                targetNodeId?: string;
                tenantId?: string;
                traceParent?: string;
                /** @enum {string} */
                triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
                triggeredBy?: string;
                updatedAt?: number;
                workerGroup?: string;
                workflowNodeId?: string;
            };
            sourceExecutionId?: string;
        };
        ResumeWorkflowRunRequest: {
            bizKey?: string;
            delayMs?: number;
            fromNodeIds?: string[];
            input?: unknown;
            overrideInput?: boolean;
            scheduledAt?: number;
        };
        ResumeWorkflowRunResponse: {
            run?: {
                active?: boolean;
                bizKey?: string;
                cancelRequested?: boolean;
                createdAt?: number;
                dagSnapshotJson?: string;
                errorCode?: string;
                errorMessage?: string;
                /** @enum {string} */
                failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
                finishedAt?: number;
                id?: string;
                inputJson?: string;
                referencedWorkerGroups?: string[];
                resultSummary?: string;
                resumedFromRunId?: string;
                scheduledAt?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                tenantId?: string;
                /** @enum {string} */
                triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
                triggeredBy?: string;
                updatedAt?: number;
                version?: number;
                workflowId?: string;
                workflowKey?: string;
            };
            sourceRunId?: string;
        };
        RollbackDefinitionRequest: {
            reason?: string;
            version?: number;
        };
        RollbackDefinitionResponse: {
            definition?: {
                alertCooldownMs?: number;
                alertFailureThreshold?: number;
                calendarKey?: string;
                consecutiveFailures?: number;
                createdAt?: number;
                defaultParams?: string;
                definitionKey?: string;
                description?: string;
                displayName?: string;
                enabled?: boolean;
                /** @enum {string} */
                executionMode?: "CLUSTER" | "BROADCAST" | "SHARDING";
                failoverMaxRetries?: number;
                groupOnlineWorkerCount?: number;
                handlerName?: string;
                handlerRegistered?: boolean;
                id?: string;
                lastAlertAt?: number;
                lastFireAt?: number;
                maxConcurrency?: number;
                maxQueueSize?: number;
                maxRetries?: number;
                /** @enum {string} */
                misfirePolicy?: "IGNORE" | "FIRE_ONCE";
                misfireThresholdMs?: number;
                nextFireAt?: number;
                onlineWorkerCount?: number;
                /** @enum {string} */
                overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
                paramsSchema?: string;
                retryBackoffMs?: number;
                runningCount?: number;
                shardFailFast?: boolean;
                shardMaxConcurrency?: number;
                shardReduceOnPartialFailure?: boolean;
                /** @enum {string} */
                source?: "CODE" | "CONSOLE" | "API";
                suppressedAlertCount?: number;
                tenantId?: string;
                timeoutMs?: number;
                triggerConfig?: string;
                /** @enum {string} */
                triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
                updatedAt?: number;
                updatedBy?: string;
                version?: number;
                workerGroup?: string;
            };
            revision?: {
                /** @enum {string} */
                action?: "CREATE" | "UPDATE" | "ENABLE" | "DISABLE" | "ROLLBACK";
                createdAt?: number;
                definitionId?: string;
                definitionKey?: string;
                diff?: {
                    after?: string;
                    before?: string;
                    field?: string;
                }[];
                id?: string;
                operator?: string;
                reason?: string;
                revisionNo?: number;
                rollbackFromRevision?: number;
                snapshot?: {
                    alertCooldownMs?: number;
                    alertFailureThreshold?: number;
                    calendarKey?: string;
                    defaultParams?: string;
                    description?: string;
                    displayName?: string;
                    enabled?: boolean;
                    /** @enum {string} */
                    executionMode?: "CLUSTER" | "BROADCAST" | "SHARDING";
                    failoverMaxRetries?: number;
                    handlerName?: string;
                    maxConcurrency?: number;
                    maxQueueSize?: number;
                    maxRetries?: number;
                    /** @enum {string} */
                    misfirePolicy?: "IGNORE" | "FIRE_ONCE";
                    misfireThresholdMs?: number;
                    /** @enum {string} */
                    overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
                    paramsSchema?: string;
                    retryBackoffMs?: number;
                    shardFailFast?: boolean;
                    shardMaxConcurrency?: number;
                    shardReduceOnPartialFailure?: boolean;
                    timeoutMs?: number;
                    triggerConfig?: string;
                    /** @enum {string} */
                    triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
                    workerGroup?: string;
                };
                tenantId?: string;
            };
            rollbackFromRevision?: number;
        };
        RollbackWorkflowRequest: {
            reason?: string;
            version?: number;
        };
        RollbackWorkflowResponse: {
            revision?: {
                /** @enum {string} */
                action?: "CREATE" | "UPDATE" | "ENABLE" | "DISABLE" | "ROLLBACK";
                createdAt?: number;
                diff?: {
                    changes?: {
                        after?: string;
                        before?: string;
                        field?: string;
                    }[];
                    dagDiff?: {
                        addedEdges?: string[];
                        addedNodes?: string[];
                        modifiedNodes?: string[];
                        removedEdges?: string[];
                        removedNodes?: string[];
                    };
                };
                id?: string;
                operator?: string;
                reason?: string;
                revisionNo?: number;
                rollbackFromRevision?: number;
                snapshot?: {
                    alertCooldownMs?: number;
                    alertFailureThreshold?: number;
                    calendarKey?: string;
                    dagJson?: string;
                    defaultInput?: string;
                    description?: string;
                    displayName?: string;
                    enabled?: boolean;
                    /** @enum {string} */
                    failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
                    maxConcurrency?: number;
                    maxQueueSize?: number;
                    /** @enum {string} */
                    misfirePolicy?: "IGNORE" | "FIRE_ONCE";
                    misfireThresholdMs?: number;
                    /** @enum {string} */
                    overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
                    triggerConfig?: string;
                    /** @enum {string} */
                    triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
                };
                tenantId?: string;
                workflowId?: string;
                workflowKey?: string;
            };
            rollbackFromRevision?: number;
            workflow?: {
                alertCooldownMs?: number;
                alertFailureThreshold?: number;
                calendarKey?: string;
                consecutiveFailures?: number;
                createdAt?: number;
                dag?: {
                    edges?: {
                        from?: string;
                        to?: string;
                    }[];
                    nodes?: {
                        branches?: {
                            expression?: string;
                            /** @enum {string} */
                            expressionType?: "RULE_TREE" | "CEL";
                            name?: string;
                            targetNodeId?: string;
                        }[];
                        continueOnFailure?: boolean;
                        defaultTargetNodeId?: string;
                        definitionKey?: string;
                        delayMs?: number;
                        id?: string;
                        /** @enum {string} */
                        joinPolicy?: "ALL_SUCCESS" | "ALL_ACTIVE_SUCCESS" | "ALL_DONE";
                        /** @enum {string} */
                        matchMode?: "FIRST_MATCH" | "ALL_MATCH";
                        maxRetries?: number;
                        name?: string;
                        paramsTemplate?: string;
                        position?: {
                            x?: number;
                            y?: number;
                        };
                        timeoutMs?: number;
                        /** @enum {string} */
                        type?: "TASK" | "CONDITION" | "DELAY";
                    }[];
                };
                dagJson?: string;
                defaultInput?: string;
                description?: string;
                displayName?: string;
                enabled?: boolean;
                /** @enum {string} */
                failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
                id?: string;
                lastAlertAt?: number;
                lastFireAt?: number;
                maxConcurrency?: number;
                maxQueueSize?: number;
                /** @enum {string} */
                misfirePolicy?: "IGNORE" | "FIRE_ONCE";
                misfireThresholdMs?: number;
                nextFireAt?: number;
                /** @enum {string} */
                overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
                referencedWorkerGroups?: string[];
                runningCount?: number;
                /** @enum {string} */
                source?: "CODE" | "CONSOLE" | "API";
                suppressedAlertCount?: number;
                tenantId?: string;
                triggerConfig?: string;
                /** @enum {string} */
                triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
                updatedAt?: number;
                updatedBy?: string;
                version?: number;
                workflowKey?: string;
            };
        };
        ToggleWorkflowRequest: {
            reason?: string;
        };
        TriggerDefinitionRequest: {
            bizKey?: string;
            /** @enum {string} */
            conflictPolicy?: "IGNORE_EXISTING" | "RESCHEDULE_IF_PENDING";
            delayMs?: number;
            params?: unknown;
            scheduledAt?: number;
        };
        TriggerWorkflowApiRequest: {
            bizKey?: string;
            /** @enum {string} */
            conflictPolicy?: "IGNORE_EXISTING" | "RESCHEDULE_IF_PENDING";
            delayMs?: number;
            input?: unknown;
            scheduledAt?: number;
        };
        UpdateCalendarRequest: {
            description?: string;
            displayName?: string;
            global?: boolean;
            rules?: {
                excludedDailyWindows?: {
                    end?: string;
                    start?: string;
                }[];
                excludedDates?: string[];
                excludedDaysOfWeek?: string[];
                excludedRanges?: {
                    end?: string;
                    start?: string;
                }[];
            };
            rulesJson?: string;
            version?: number;
            zoneId?: string;
        };
        UpdateDefinitionRequest: {
            alertCooldownMs?: number;
            alertFailureThreshold?: number;
            calendarKey?: string;
            defaultParams?: string;
            description?: string;
            displayName?: string;
            enabled?: boolean;
            /** @enum {string} */
            executionMode?: "CLUSTER" | "BROADCAST" | "SHARDING";
            failoverMaxRetries?: number;
            handlerName?: string;
            maxConcurrency?: number;
            maxQueueSize?: number;
            maxRetries?: number;
            /** @enum {string} */
            misfirePolicy?: "IGNORE" | "FIRE_ONCE";
            misfireThresholdMs?: number;
            /** @enum {string} */
            overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
            paramsSchema?: string;
            reason?: string;
            retryBackoffMs?: number;
            shardFailFast?: boolean;
            shardMaxConcurrency?: number;
            shardReduceOnPartialFailure?: boolean;
            timeoutMs?: number;
            triggerConfig?: string;
            /** @enum {string} */
            triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
            version?: number;
            workerGroup?: string;
        };
        UpdateWorkflowRequest: {
            alertCooldownMs?: number;
            alertFailureThreshold?: number;
            calendarKey?: string;
            dag?: {
                edges?: {
                    from?: string;
                    to?: string;
                }[];
                nodes?: {
                    branches?: {
                        expression?: string;
                        /** @enum {string} */
                        expressionType?: "RULE_TREE" | "CEL";
                        name?: string;
                        targetNodeId?: string;
                    }[];
                    continueOnFailure?: boolean;
                    defaultTargetNodeId?: string;
                    definitionKey?: string;
                    delayMs?: number;
                    id?: string;
                    /** @enum {string} */
                    joinPolicy?: "ALL_SUCCESS" | "ALL_ACTIVE_SUCCESS" | "ALL_DONE";
                    /** @enum {string} */
                    matchMode?: "FIRST_MATCH" | "ALL_MATCH";
                    maxRetries?: number;
                    name?: string;
                    paramsTemplate?: string;
                    position?: {
                        x?: number;
                        y?: number;
                    };
                    timeoutMs?: number;
                    /** @enum {string} */
                    type?: "TASK" | "CONDITION" | "DELAY";
                }[];
            };
            dagJson?: string;
            defaultInput?: string;
            description?: string;
            displayName?: string;
            enabled?: boolean;
            /** @enum {string} */
            failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
            maxConcurrency?: number;
            maxQueueSize?: number;
            /** @enum {string} */
            misfirePolicy?: "IGNORE" | "FIRE_ONCE";
            misfireThresholdMs?: number;
            /** @enum {string} */
            overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
            reason?: string;
            triggerConfig?: string;
            /** @enum {string} */
            triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
            version?: number;
        };
        ValidateWorkflowDagRequest: {
            dag?: {
                edges?: {
                    from?: string;
                    to?: string;
                }[];
                nodes?: {
                    branches?: {
                        expression?: string;
                        /** @enum {string} */
                        expressionType?: "RULE_TREE" | "CEL";
                        name?: string;
                        targetNodeId?: string;
                    }[];
                    continueOnFailure?: boolean;
                    defaultTargetNodeId?: string;
                    definitionKey?: string;
                    delayMs?: number;
                    id?: string;
                    /** @enum {string} */
                    joinPolicy?: "ALL_SUCCESS" | "ALL_ACTIVE_SUCCESS" | "ALL_DONE";
                    /** @enum {string} */
                    matchMode?: "FIRST_MATCH" | "ALL_MATCH";
                    maxRetries?: number;
                    name?: string;
                    paramsTemplate?: string;
                    position?: {
                        x?: number;
                        y?: number;
                    };
                    timeoutMs?: number;
                    /** @enum {string} */
                    type?: "TASK" | "CONDITION" | "DELAY";
                }[];
            };
            dagJson?: string;
        };
        ValidateWorkflowDagResponse: {
            dag?: {
                edges?: {
                    from?: string;
                    to?: string;
                }[];
                nodes?: {
                    branches?: {
                        expression?: string;
                        /** @enum {string} */
                        expressionType?: "RULE_TREE" | "CEL";
                        name?: string;
                        targetNodeId?: string;
                    }[];
                    continueOnFailure?: boolean;
                    defaultTargetNodeId?: string;
                    definitionKey?: string;
                    delayMs?: number;
                    id?: string;
                    /** @enum {string} */
                    joinPolicy?: "ALL_SUCCESS" | "ALL_ACTIVE_SUCCESS" | "ALL_DONE";
                    /** @enum {string} */
                    matchMode?: "FIRST_MATCH" | "ALL_MATCH";
                    maxRetries?: number;
                    name?: string;
                    paramsTemplate?: string;
                    position?: {
                        x?: number;
                        y?: number;
                    };
                    timeoutMs?: number;
                    /** @enum {string} */
                    type?: "TASK" | "CONDITION" | "DELAY";
                }[];
            };
            dagJson?: string;
            referencedDefinitionKeys?: string[];
            referencedWorkerGroups?: string[];
            topologicalOrder?: string[];
            valid?: boolean;
        };
        WorkerNodeDetailResponse: {
            activeExecutions?: {
                active?: boolean;
                attempt?: number;
                bizKey?: string;
                cancelRequested?: boolean;
                createdAt?: number;
                definitionId?: string;
                definitionKey?: string;
                errorCode?: string;
                errorMessage?: string;
                errorStack?: string;
                /** @enum {string} */
                executionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
                failoverAttempts?: number;
                finishedAt?: number;
                handlerName?: string;
                id?: string;
                leaseOwner?: string;
                maxRetries?: number;
                outputJson?: string;
                paramsSnapshot?: string;
                parentExecutionId?: string;
                resultSummary?: string;
                resumedFromExecutionId?: string;
                reusedSnapshot?: boolean;
                rootExecutionId?: string;
                scheduledAt?: number;
                shardIndex?: number;
                shardTotal?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                targetNodeId?: string;
                tenantId?: string;
                traceParent?: string;
                /** @enum {string} */
                triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
                triggeredBy?: string;
                updatedAt?: number;
                workerGroup?: string;
                workflowNodeId?: string;
            }[];
            node?: {
                activeCount?: number;
                hostName?: string;
                ipAddress?: string;
                lastHeartbeatAt?: number;
                maxConcurrency?: number;
                nodeId?: string;
                /** @enum {string} */
                offlineReason?: "GRACEFUL_SHUTDOWN" | "HEARTBEAT_TIMEOUT";
                registeredHandlers?: string[];
                roles?: string[];
                rolesMask?: number;
                runtimeMetadata?: string;
                serverTimeMs?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "ONLINE" | "OFFLINE";
                /** @enum {string} */
                transportMode?: "DIRECT_JDBC" | "HTTP_PULL";
                workerGroup?: string;
            };
            recentExecutions?: {
                active?: boolean;
                attempt?: number;
                bizKey?: string;
                cancelRequested?: boolean;
                createdAt?: number;
                definitionId?: string;
                definitionKey?: string;
                errorCode?: string;
                errorMessage?: string;
                errorStack?: string;
                /** @enum {string} */
                executionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
                failoverAttempts?: number;
                finishedAt?: number;
                handlerName?: string;
                id?: string;
                leaseOwner?: string;
                maxRetries?: number;
                outputJson?: string;
                paramsSnapshot?: string;
                parentExecutionId?: string;
                resultSummary?: string;
                resumedFromExecutionId?: string;
                reusedSnapshot?: boolean;
                rootExecutionId?: string;
                scheduledAt?: number;
                shardIndex?: number;
                shardTotal?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                targetNodeId?: string;
                tenantId?: string;
                traceParent?: string;
                /** @enum {string} */
                triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
                triggeredBy?: string;
                updatedAt?: number;
                workerGroup?: string;
                workflowNodeId?: string;
            }[];
            serverTimeMs?: number;
        };
        WorkerNodeResponse: {
            activeCount?: number;
            hostName?: string;
            ipAddress?: string;
            lastHeartbeatAt?: number;
            maxConcurrency?: number;
            nodeId?: string;
            /** @enum {string} */
            offlineReason?: "GRACEFUL_SHUTDOWN" | "HEARTBEAT_TIMEOUT";
            registeredHandlers?: string[];
            roles?: string[];
            rolesMask?: number;
            runtimeMetadata?: string;
            serverTimeMs?: number;
            startedAt?: number;
            /** @enum {string} */
            status?: "ONLINE" | "OFFLINE";
            /** @enum {string} */
            transportMode?: "DIRECT_JDBC" | "HTTP_PULL";
            workerGroup?: string;
        };
        WorkflowDefinitionResponse: {
            alertCooldownMs?: number;
            alertFailureThreshold?: number;
            calendarKey?: string;
            consecutiveFailures?: number;
            createdAt?: number;
            dag?: {
                edges?: {
                    from?: string;
                    to?: string;
                }[];
                nodes?: {
                    branches?: {
                        expression?: string;
                        /** @enum {string} */
                        expressionType?: "RULE_TREE" | "CEL";
                        name?: string;
                        targetNodeId?: string;
                    }[];
                    continueOnFailure?: boolean;
                    defaultTargetNodeId?: string;
                    definitionKey?: string;
                    delayMs?: number;
                    id?: string;
                    /** @enum {string} */
                    joinPolicy?: "ALL_SUCCESS" | "ALL_ACTIVE_SUCCESS" | "ALL_DONE";
                    /** @enum {string} */
                    matchMode?: "FIRST_MATCH" | "ALL_MATCH";
                    maxRetries?: number;
                    name?: string;
                    paramsTemplate?: string;
                    position?: {
                        x?: number;
                        y?: number;
                    };
                    timeoutMs?: number;
                    /** @enum {string} */
                    type?: "TASK" | "CONDITION" | "DELAY";
                }[];
            };
            dagJson?: string;
            defaultInput?: string;
            description?: string;
            displayName?: string;
            enabled?: boolean;
            /** @enum {string} */
            failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
            id?: string;
            lastAlertAt?: number;
            lastFireAt?: number;
            maxConcurrency?: number;
            maxQueueSize?: number;
            /** @enum {string} */
            misfirePolicy?: "IGNORE" | "FIRE_ONCE";
            misfireThresholdMs?: number;
            nextFireAt?: number;
            /** @enum {string} */
            overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
            referencedWorkerGroups?: string[];
            runningCount?: number;
            /** @enum {string} */
            source?: "CODE" | "CONSOLE" | "API";
            suppressedAlertCount?: number;
            tenantId?: string;
            triggerConfig?: string;
            /** @enum {string} */
            triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
            updatedAt?: number;
            updatedBy?: string;
            version?: number;
            workflowKey?: string;
        };
        WorkflowNodeRunResponse: {
            createdAt?: number;
            definitionKey?: string;
            errorCode?: string;
            errorMessage?: string;
            executionId?: string;
            finishedAt?: number;
            id?: string;
            nodeId?: string;
            /** @enum {string} */
            nodeType?: "TASK" | "CONDITION" | "DELAY";
            outputJson?: string;
            resumeAt?: number;
            reusedFromExecutionId?: string;
            runId?: string;
            startedAt?: number;
            /** @enum {string} */
            status?: "PENDING" | "RUNNING" | "WAITING_DELAY" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "SKIPPED";
            tenantId?: string;
            updatedAt?: number;
            version?: number;
            workerGroup?: string;
        };
        WorkflowRevisionDetailResponse: {
            /** @enum {string} */
            action?: "CREATE" | "UPDATE" | "ENABLE" | "DISABLE" | "ROLLBACK";
            createdAt?: number;
            diff?: {
                changes?: {
                    after?: string;
                    before?: string;
                    field?: string;
                }[];
                dagDiff?: {
                    addedEdges?: string[];
                    addedNodes?: string[];
                    modifiedNodes?: string[];
                    removedEdges?: string[];
                    removedNodes?: string[];
                };
            };
            id?: string;
            operator?: string;
            reason?: string;
            revisionNo?: number;
            rollbackFromRevision?: number;
            snapshot?: {
                alertCooldownMs?: number;
                alertFailureThreshold?: number;
                calendarKey?: string;
                dagJson?: string;
                defaultInput?: string;
                description?: string;
                displayName?: string;
                enabled?: boolean;
                /** @enum {string} */
                failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
                maxConcurrency?: number;
                maxQueueSize?: number;
                /** @enum {string} */
                misfirePolicy?: "IGNORE" | "FIRE_ONCE";
                misfireThresholdMs?: number;
                /** @enum {string} */
                overlappingPolicy?: "SKIP" | "QUEUE" | "CONCURRENT" | "CANCEL_PREVIOUS";
                triggerConfig?: string;
                /** @enum {string} */
                triggerType?: "CRON" | "FIXED_RATE" | "FIXED_DELAY" | "MANUAL" | "ONE_SHOT";
            };
            tenantId?: string;
            workflowId?: string;
            workflowKey?: string;
        };
        WorkflowRevisionSummaryResponse: {
            /** @enum {string} */
            action?: "CREATE" | "UPDATE" | "ENABLE" | "DISABLE" | "ROLLBACK";
            createdAt?: number;
            diff?: {
                changes?: {
                    after?: string;
                    before?: string;
                    field?: string;
                }[];
                dagDiff?: {
                    addedEdges?: string[];
                    addedNodes?: string[];
                    modifiedNodes?: string[];
                    removedEdges?: string[];
                    removedNodes?: string[];
                };
            };
            id?: string;
            operator?: string;
            reason?: string;
            revisionNo?: number;
            rollbackFromRevision?: number;
            tenantId?: string;
            workflowId?: string;
            workflowKey?: string;
        };
        WorkflowRunDetailResponse: {
            dag?: {
                edges?: {
                    from?: string;
                    to?: string;
                }[];
                nodes?: {
                    branches?: {
                        expression?: string;
                        /** @enum {string} */
                        expressionType?: "RULE_TREE" | "CEL";
                        name?: string;
                        targetNodeId?: string;
                    }[];
                    continueOnFailure?: boolean;
                    defaultTargetNodeId?: string;
                    definitionKey?: string;
                    delayMs?: number;
                    id?: string;
                    /** @enum {string} */
                    joinPolicy?: "ALL_SUCCESS" | "ALL_ACTIVE_SUCCESS" | "ALL_DONE";
                    /** @enum {string} */
                    matchMode?: "FIRST_MATCH" | "ALL_MATCH";
                    maxRetries?: number;
                    name?: string;
                    paramsTemplate?: string;
                    position?: {
                        x?: number;
                        y?: number;
                    };
                    timeoutMs?: number;
                    /** @enum {string} */
                    type?: "TASK" | "CONDITION" | "DELAY";
                }[];
            };
            nodes?: {
                createdAt?: number;
                definitionKey?: string;
                errorCode?: string;
                errorMessage?: string;
                executionId?: string;
                finishedAt?: number;
                id?: string;
                nodeId?: string;
                /** @enum {string} */
                nodeType?: "TASK" | "CONDITION" | "DELAY";
                outputJson?: string;
                resumeAt?: number;
                reusedFromExecutionId?: string;
                runId?: string;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "WAITING_DELAY" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "SKIPPED";
                tenantId?: string;
                updatedAt?: number;
                version?: number;
                workerGroup?: string;
            }[];
            run?: {
                active?: boolean;
                bizKey?: string;
                cancelRequested?: boolean;
                createdAt?: number;
                dagSnapshotJson?: string;
                errorCode?: string;
                errorMessage?: string;
                /** @enum {string} */
                failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
                finishedAt?: number;
                id?: string;
                inputJson?: string;
                referencedWorkerGroups?: string[];
                resultSummary?: string;
                resumedFromRunId?: string;
                scheduledAt?: number;
                startedAt?: number;
                /** @enum {string} */
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                tenantId?: string;
                /** @enum {string} */
                triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
                triggeredBy?: string;
                updatedAt?: number;
                version?: number;
                workflowId?: string;
                workflowKey?: string;
            };
        };
        WorkflowRunResponse: {
            active?: boolean;
            bizKey?: string;
            cancelRequested?: boolean;
            createdAt?: number;
            dagSnapshotJson?: string;
            errorCode?: string;
            errorMessage?: string;
            /** @enum {string} */
            failurePolicy?: "FAIL_FAST" | "WAIT_ACTIVE";
            finishedAt?: number;
            id?: string;
            inputJson?: string;
            referencedWorkerGroups?: string[];
            resultSummary?: string;
            resumedFromRunId?: string;
            scheduledAt?: number;
            startedAt?: number;
            /** @enum {string} */
            status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
            tenantId?: string;
            /** @enum {string} */
            triggerSource?: "SCHEDULED" | "MANUAL" | "ONE_SHOT" | "RERUN";
            triggeredBy?: string;
            updatedAt?: number;
            version?: number;
            workflowId?: string;
            workflowKey?: string;
        };
    };
    responses: never;
    parameters: never;
    requestBodies: never;
    headers: never;
    pathItems: never;
}
export type $defs = Record<string, never>;
export interface operations {
    bootstrap: {
        parameters: {
            query?: {
                embed?: boolean;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["BootstrapResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listCalendars: {
        parameters: {
            query?: {
                includeGlobal?: boolean;
                keyword?: string;
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["ExclusionCalendarResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    createCalendar: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["CreateCalendarRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ExclusionCalendarResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    exportCalendars: {
        parameters: {
            query?: {
                includeGlobal?: boolean;
                keys?: string;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CalendarExportResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    importCalendars: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["ImportCalendarsRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ImportCalendarsResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    getCalendar: {
        parameters: {
            query?: {
                scope?: "resolved" | "tenant" | "global";
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ExclusionCalendarResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    updateCalendar: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["UpdateCalendarRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ExclusionCalendarResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    deleteCalendar: {
        parameters: {
            query?: {
                scope?: "tenant" | "global";
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    previewCron: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["CronPreviewRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CronPreviewResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listDefinitions: {
        parameters: {
            query?: {
                workerGroup?: string;
                keyword?: string;
                triggerType?: string;
                enabled?: boolean;
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["JobDefinitionResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    createDefinition: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["CreateDefinitionRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["JobDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    batchDisableDefinitions: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["BatchToggleDefinitionsRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["BatchToggleDefinitionsResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    batchEnableDefinitions: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["BatchToggleDefinitionsRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["BatchToggleDefinitionsResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    getDefinition: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["JobDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    updateDefinition: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["UpdateDefinitionRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["JobDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    deleteDefinition: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    disableDefinition: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["JobDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    enableDefinition: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["JobDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listDefinitionRevisions: {
        parameters: {
            query?: {
                action?: "CREATE" | "UPDATE" | "ENABLE" | "DISABLE" | "ROLLBACK";
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["DefinitionRevisionSummaryResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    getDefinitionRevision: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
                revisionNo: number;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DefinitionRevisionDetailResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    rollbackDefinition: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
                revisionNo: number;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["RollbackDefinitionRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RollbackDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    getDefinitionSchema: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DefinitionSchemaResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    triggerDefinition: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["TriggerDefinitionRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["JobExecutionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listExecutions: {
        parameters: {
            query?: {
                definitionKey?: string;
                workerGroup?: string;
                status?: string;
                triggerSource?: string;
                bizKey?: string;
                traceParent?: string;
                from?: string;
                to?: string;
                executionKind?: "STANDARD" | "BROADCAST_PARENT" | "BROADCAST_CHILD" | "SHARD_PARENT" | "SHARD_MAP" | "SHARD_TASK" | "SHARD_REDUCE" | "WORKFLOW_NODE";
                topLevelOnly?: boolean;
                leaseOwner?: string;
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["JobExecutionResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    cancelExecutionByBizKey: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["CancelByBizKeyRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CancelByBizKeyResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    getExecution: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                id: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["JobExecutionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    cancelExecution: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                id: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CancelExecutionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listExecutionChildren: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                id: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ExecutionChildrenResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listExecutionLogs: {
        parameters: {
            query?: {
                attempt?: number;
                afterSeq?: number;
                limit?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                id: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ExecutionLogPageResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    streamExecutionLogs: {
        parameters: {
            query?: never;
            header?: {
                /** @description 断点游标，格式为 <attempt>:<seq> */
                "Last-Event-ID"?: string;
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                id: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "text/event-stream": string;
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            501: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            503: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    rerunExecution: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                id: string;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["RerunExecutionRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RerunExecutionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    resumeFailedShards: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                id: string;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["ResumeShardingExecutionRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ResumeShardingExecutionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listExecutionShards: {
        parameters: {
            query?: {
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                id: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ExecutionShardsResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listHandlers: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["HandlerSummaryResponse"][];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    searchLogs: {
        parameters: {
            query?: {
                keyword?: string;
                definitionKey?: string;
                workerGroup?: string;
                level?: "INFO" | "WARN" | "ERROR" | "SYSTEM";
                from?: string;
                to?: string;
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["LogSearchHitResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            501: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            503: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listNodes: {
        parameters: {
            query?: {
                workerGroup?: string;
                status?: string;
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["WorkerNodeResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    cleanupOfflineNodes: {
        parameters: {
            query?: {
                workerGroup?: string;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CleanupOfflineNodesResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    nodeDetail: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                nodeId: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkerNodeDetailResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    deleteOfflineNode: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                nodeId: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    openApi: {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": Record<string, never>;
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    overviewMetrics: {
        parameters: {
            query?: {
                from?: string;
                to?: string;
                buckets?: number;
                workerGroup?: string;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["OverviewMetricsResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listWorkflowRuns: {
        parameters: {
            query?: {
                workflowKey?: string;
                status?: "PENDING" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "DISCARDED";
                bizKey?: string;
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["WorkflowRunResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    cancelWorkflowRunByBizKey: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["CancelWorkflowRunByBizKeyRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CancelWorkflowRunByBizKeyResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    getWorkflowRunDetail: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                runId: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkflowRunDetailResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    cancelWorkflowRun: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                runId: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CancelWorkflowRunResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    resumeWorkflowRun: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                runId: string;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["ResumeWorkflowRunRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ResumeWorkflowRunResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listWorkflows: {
        parameters: {
            query?: {
                keyword?: string;
                triggerType?: "CRON" | "MANUAL";
                enabled?: boolean;
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["WorkflowDefinitionResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    createWorkflow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["CreateWorkflowRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkflowDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    validateWorkflowDag: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["ValidateWorkflowDagRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ValidateWorkflowDagResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    getWorkflow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkflowDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    updateWorkflow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["UpdateWorkflowRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkflowDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    deleteWorkflow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    disableWorkflow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["ToggleWorkflowRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkflowDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    enableWorkflow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["ToggleWorkflowRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkflowDefinitionResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    listWorkflowRevisions: {
        parameters: {
            query?: {
                action?: "CREATE" | "UPDATE" | "ENABLE" | "DISABLE" | "ROLLBACK";
                page?: number;
                size?: number;
            };
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items?: components["schemas"]["WorkflowRevisionSummaryResponse"][];
                        page?: number;
                        size?: number;
                        total?: number;
                    };
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    getWorkflowRevision: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
                revisionNo: number;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkflowRevisionDetailResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    rollbackWorkflow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
                revisionNo: number;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["RollbackWorkflowRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RollbackWorkflowResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
    triggerWorkflow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 可选租户覆盖请求头（跨租户切换或操作 global 域须具备 ateng-job:tenant:admin） */
                "X-Tenant-Id"?: string;
            };
            path: {
                key: string;
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["TriggerWorkflowApiRequest"];
            };
        };
        responses: {
            /** @description 操作成功 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["WorkflowRunResponse"];
                };
            };
            /** @description RFC 9457 Problem Details */
            400: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            401: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            403: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
            /** @description RFC 9457 Problem Details */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["ProblemDetail"];
                };
            };
        };
    };
}
