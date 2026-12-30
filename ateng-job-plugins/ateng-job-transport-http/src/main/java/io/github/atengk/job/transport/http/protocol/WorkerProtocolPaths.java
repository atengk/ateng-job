package io.github.atengk.job.transport.http.protocol;

/**
 * {@code /internal/worker/*} 跨库机器通信 HTTP 端点路径常量，与控制台 {@code /ateng-job/api/v1/*} 彻底物理隔离。
 *
 * @author Ateng
 * @since 2026-12-29
 */
public final class WorkerProtocolPaths {

    public static final String BASE_PATH = "/internal/worker";
    public static final String HANDLERS_REGISTER = BASE_PATH + "/handlers/register";
    public static final String CLAIM = BASE_PATH + "/claim";
    public static final String HEARTBEAT = BASE_PATH + "/heartbeat";
    public static final String LOGS = BASE_PATH + "/logs";
    public static final String COMPLETE = BASE_PATH + "/complete";
    public static final String RETRY = BASE_PATH + "/retry";
    public static final String NODE_HEARTBEAT = BASE_PATH + "/node/heartbeat";
    public static final String NODE_DEREGISTER = BASE_PATH + "/node/deregister";
    public static final String SHARDS_DISPATCH = BASE_PATH + "/shards/dispatch";
    public static final String SHARDS_RESULTS = BASE_PATH + "/shards/results";
    public static final String SHARDS_SUMMARY = BASE_PATH + "/shards/summary";

    /**
     * 远程编程管控客户端（{@code HttpJobClient}）机器端点基础路径。
     */
    public static final String CLIENT_BASE_PATH = BASE_PATH + "/client";
    public static final String CLIENT_ENQUEUE = CLIENT_BASE_PATH + "/enqueue";
    public static final String CLIENT_CANCEL_BY_BIZ_KEY = CLIENT_BASE_PATH + "/cancel-by-biz-key";
    public static final String CLIENT_CANCEL_BY_ID = CLIENT_BASE_PATH + "/cancel-by-id";
    public static final String CLIENT_EXECUTION_GET = CLIENT_BASE_PATH + "/executions/get";
    public static final String CLIENT_EXECUTION_ACTIVE = CLIENT_BASE_PATH + "/executions/active";
    public static final String CLIENT_EXECUTION_LOGS = CLIENT_BASE_PATH + "/executions/logs";
    public static final String CLIENT_EXECUTION_BY_DEFINITION = CLIENT_BASE_PATH + "/executions/by-definition";
    public static final String CLIENT_EXECUTION_CHILDREN = CLIENT_BASE_PATH + "/executions/children";
    public static final String CLIENT_EXECUTION_RERUN = CLIENT_BASE_PATH + "/executions/rerun";
    public static final String CLIENT_EXECUTION_SHARDS_QUERY = CLIENT_BASE_PATH + "/executions/shards/query";
    public static final String CLIENT_EXECUTION_SHARDS_RESUME = CLIENT_BASE_PATH + "/executions/shards/resume";
    public static final String CLIENT_DEFINITION_GET = CLIENT_BASE_PATH + "/definitions/get";
    public static final String CLIENT_DEFINITION_LIST = CLIENT_BASE_PATH + "/definitions/list";
    public static final String CLIENT_DEFINITION_CREATE = CLIENT_BASE_PATH + "/definitions/create";
    public static final String CLIENT_DEFINITION_UPDATE = CLIENT_BASE_PATH + "/definitions/update";
    public static final String CLIENT_DEFINITION_SAVE_OR_UPDATE = CLIENT_BASE_PATH + "/definitions/save-or-update";
    public static final String CLIENT_DEFINITION_SET_ENABLED = CLIENT_BASE_PATH + "/definitions/set-enabled";
    public static final String CLIENT_DEFINITION_DELETE = CLIENT_BASE_PATH + "/definitions/delete";
    public static final String CLIENT_DEFINITION_TRIGGER = CLIENT_BASE_PATH + "/definitions/trigger";
    public static final String CLIENT_DEFINITION_REVISIONS_QUERY = CLIENT_BASE_PATH + "/definitions/revisions/query";
    public static final String CLIENT_DEFINITION_REVISIONS_GET = CLIENT_BASE_PATH + "/definitions/revisions/get";
    public static final String CLIENT_DEFINITION_REVISIONS_LIST = CLIENT_BASE_PATH + "/definitions/revisions/list";
    public static final String CLIENT_DEFINITION_ROLLBACK = CLIENT_BASE_PATH + "/definitions/rollback";
    public static final String CLIENT_CRON_PREVIEW = CLIENT_BASE_PATH + "/cron/preview";
    public static final String CLIENT_WORKER_NODE_GET = CLIENT_BASE_PATH + "/worker-nodes/get";
    public static final String CLIENT_WORKER_NODE_LIST = CLIENT_BASE_PATH + "/worker-nodes/list";

    /**
     * 远程工作流编程管控客户端（{@code HttpWorkflowClient}）机器端点路径。
     */
    public static final String CLIENT_WORKFLOW_CREATE = CLIENT_BASE_PATH + "/workflows/create";
    public static final String CLIENT_WORKFLOW_UPDATE = CLIENT_BASE_PATH + "/workflows/update";
    public static final String CLIENT_WORKFLOW_SAVE_OR_UPDATE = CLIENT_BASE_PATH + "/workflows/save-or-update";
    public static final String CLIENT_WORKFLOW_SET_ENABLED = CLIENT_BASE_PATH + "/workflows/set-enabled";
    public static final String CLIENT_WORKFLOW_DELETE = CLIENT_BASE_PATH + "/workflows/delete";
    public static final String CLIENT_WORKFLOW_GET = CLIENT_BASE_PATH + "/workflows/get";
    public static final String CLIENT_WORKFLOW_GET_BY_ID = CLIENT_BASE_PATH + "/workflows/get-by-id";
    public static final String CLIENT_WORKFLOW_LIST = CLIENT_BASE_PATH + "/workflows/list";
    public static final String CLIENT_WORKFLOW_QUERY = CLIENT_BASE_PATH + "/workflows/query";
    public static final String CLIENT_WORKFLOW_VALIDATE_DAG = CLIENT_BASE_PATH + "/workflows/validate-dag";
    public static final String CLIENT_WORKFLOW_REVISIONS_QUERY = CLIENT_BASE_PATH + "/workflows/revisions/query";
    public static final String CLIENT_WORKFLOW_REVISIONS_GET = CLIENT_BASE_PATH + "/workflows/revisions/get";
    public static final String CLIENT_WORKFLOW_REVISIONS_LIST = CLIENT_BASE_PATH + "/workflows/revisions/list";
    public static final String CLIENT_WORKFLOW_ROLLBACK = CLIENT_BASE_PATH + "/workflows/rollback";
    public static final String CLIENT_WORKFLOW_TRIGGER = CLIENT_BASE_PATH + "/workflows/trigger";
    public static final String CLIENT_WORKFLOW_RUN_GET = CLIENT_BASE_PATH + "/workflow-runs/get";
    public static final String CLIENT_WORKFLOW_RUN_DETAIL = CLIENT_BASE_PATH + "/workflow-runs/detail";
    public static final String CLIENT_WORKFLOW_RUN_NODES = CLIENT_BASE_PATH + "/workflow-runs/nodes";
    public static final String CLIENT_WORKFLOW_RUN_QUERY = CLIENT_BASE_PATH + "/workflow-runs/query";
    public static final String CLIENT_WORKFLOW_RUN_CANCEL = CLIENT_BASE_PATH + "/workflow-runs/cancel";
    public static final String CLIENT_WORKFLOW_RUN_CANCEL_BY_BIZ_KEY = CLIENT_BASE_PATH + "/workflow-runs/cancel-by-biz-key";
    public static final String CLIENT_WORKFLOW_RUN_RESUME = CLIENT_BASE_PATH + "/workflow-runs/resume";

    private WorkerProtocolPaths() {
    }
}
