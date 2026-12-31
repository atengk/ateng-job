/**
 * 基于 OpenAPI 3.1.0 自动生成类型派生的业务类型别名与 6 项权限码常量。
 *
 * @author Ateng
 * @since 2026-12-28
 */
import type { components } from './openapi.generated';

type Schemas = components['schemas'];

export type BootstrapResponse = Schemas['BootstrapResponse'];
export type BootstrapCapabilities = NonNullable<BootstrapResponse['capabilities']>;
export type OverviewMetricsResponse = Schemas['OverviewMetricsResponse'];
export type ExecutionMetricBucket = NonNullable<OverviewMetricsResponse['trend']>[number];
export type HandlerSummaryResponse = Schemas['HandlerSummaryResponse'];
export type JobDefinitionResponse = Schemas['JobDefinitionResponse'];
export type CreateDefinitionRequest = Schemas['CreateDefinitionRequest'];
export type UpdateDefinitionRequest = Schemas['UpdateDefinitionRequest'];
export type BatchToggleDefinitionsRequest = Schemas['BatchToggleDefinitionsRequest'];
export type BatchToggleDefinitionsResponse = Schemas['BatchToggleDefinitionsResponse'];
export type BatchFailureItem = NonNullable<BatchToggleDefinitionsResponse['failed']>[number];
export type TriggerDefinitionRequest = Schemas['TriggerDefinitionRequest'];
export type DefinitionSchemaResponse = Schemas['DefinitionSchemaResponse'];
export type DefinitionRevisionSummaryResponse = Schemas['DefinitionRevisionSummaryResponse'];
export type DefinitionRevisionDetailResponse = Schemas['DefinitionRevisionDetailResponse'];
export type DefinitionRevisionDiffItem = NonNullable<DefinitionRevisionSummaryResponse['diff']>[number];
export type RollbackDefinitionRequest = Schemas['RollbackDefinitionRequest'];
export type RollbackDefinitionResponse = Schemas['RollbackDefinitionResponse'];
export type CronPreviewRequest = Schemas['CronPreviewRequest'];
export type CronPreviewResponse = Schemas['CronPreviewResponse'];
export type ExclusionCalendarResponse = Schemas['ExclusionCalendarResponse'];
export type ExclusionCalendarRulesPayload = NonNullable<ExclusionCalendarResponse['rules']>;
export type CreateCalendarRequest = Schemas['CreateCalendarRequest'];
export type UpdateCalendarRequest = Schemas['UpdateCalendarRequest'];
export type CalendarExportResponse = Schemas['CalendarExportResponse'];
export type CalendarBundleItem = NonNullable<CalendarExportResponse['calendars']>[number];
export type ImportCalendarsRequest = Schemas['ImportCalendarsRequest'];
export type ImportCalendarsResponse = Schemas['ImportCalendarsResponse'];
export type JobExecutionResponse = Schemas['JobExecutionResponse'];
export type ExecutionChildrenResponse = Schemas['ExecutionChildrenResponse'];
export type ExecutionShardsResponse = Schemas['ExecutionShardsResponse'];
export type CancelExecutionResponse = Schemas['CancelExecutionResponse'];
export type CancelByBizKeyRequest = Schemas['CancelByBizKeyRequest'];
export type CancelByBizKeyResponse = Schemas['CancelByBizKeyResponse'];
export type RerunExecutionRequest = Schemas['RerunExecutionRequest'];
export type RerunExecutionResponse = Schemas['RerunExecutionResponse'];
export type ResumeShardingExecutionRequest = Schemas['ResumeShardingExecutionRequest'];
export type ResumeShardingExecutionResponse = Schemas['ResumeShardingExecutionResponse'];
export type ExecutionLogItemResponse = Schemas['ExecutionLogItemResponse'];
export type ExecutionLogPageResponse = Schemas['ExecutionLogPageResponse'];
export type ExecutionLogHeartbeatEvent = Schemas['ExecutionLogHeartbeatEvent'];
export type ExecutionLogEndEvent = Schemas['ExecutionLogEndEvent'];
export type LogSearchHitResponse = Schemas['LogSearchHitResponse'];
export type WorkerNodeResponse = Schemas['WorkerNodeResponse'];
export type WorkflowDefinitionResponse = Schemas['WorkflowDefinitionResponse'];
export type CreateWorkflowRequest = Schemas['CreateWorkflowRequest'];
export type UpdateWorkflowRequest = Schemas['UpdateWorkflowRequest'];
export type ToggleWorkflowRequest = Schemas['ToggleWorkflowRequest'];
export type ValidateWorkflowDagRequest = Schemas['ValidateWorkflowDagRequest'];
export type ValidateWorkflowDagResponse = Schemas['ValidateWorkflowDagResponse'];
export type WorkflowDagPayload = NonNullable<WorkflowDefinitionResponse['dag']>;
export type WorkflowDagNodePayload = NonNullable<WorkflowDagPayload['nodes']>[number];
export type WorkflowDagEdgePayload = NonNullable<WorkflowDagPayload['edges']>[number];
export type WorkflowConditionBranchPayload = NonNullable<WorkflowDagNodePayload['branches']>[number];
export type WorkflowRevisionSummaryResponse = Schemas['WorkflowRevisionSummaryResponse'];
export type WorkflowRevisionDetailResponse = Schemas['WorkflowRevisionDetailResponse'];
export type RollbackWorkflowRequest = Schemas['RollbackWorkflowRequest'];
export type RollbackWorkflowResponse = Schemas['RollbackWorkflowResponse'];
export type TriggerWorkflowApiRequest = Schemas['TriggerWorkflowApiRequest'];
export type WorkflowRunResponse = Schemas['WorkflowRunResponse'];
export type WorkflowRunDetailResponse = Schemas['WorkflowRunDetailResponse'];
export type WorkflowNodeRunResponse = Schemas['WorkflowNodeRunResponse'];
export type CancelWorkflowRunResponse = Schemas['CancelWorkflowRunResponse'];
export type CancelWorkflowRunByBizKeyRequest = Schemas['CancelWorkflowRunByBizKeyRequest'];
export type CancelWorkflowRunByBizKeyResponse = Schemas['CancelWorkflowRunByBizKeyResponse'];
export type ResumeWorkflowRunRequest = Schemas['ResumeWorkflowRunRequest'];
export type ResumeWorkflowRunResponse = Schemas['ResumeWorkflowRunResponse'];
export type ProblemDetail = Schemas['ProblemDetail'];

export type TriggerType = NonNullable<JobDefinitionResponse['triggerType']>;
export type ExecutionMode = NonNullable<JobDefinitionResponse['executionMode']>;
export type OverlappingPolicy = NonNullable<JobDefinitionResponse['overlappingPolicy']>;
export type MisfirePolicy = NonNullable<JobDefinitionResponse['misfirePolicy']>;
export type BizKeyConflictPolicy = NonNullable<TriggerDefinitionRequest['conflictPolicy']>;
export type DefinitionRevisionAction = NonNullable<DefinitionRevisionSummaryResponse['action']>;
export type JobExecutionStatus = NonNullable<JobExecutionResponse['status']>;
export type ExecutionKind = NonNullable<JobExecutionResponse['executionKind']>;
export type TriggerSource = NonNullable<JobExecutionResponse['triggerSource']>;
export type LogLevel = NonNullable<ExecutionLogItemResponse['level']>;
export type WorkerNodeStatus = NonNullable<WorkerNodeResponse['status']>;
export type WorkerTransportMode = NonNullable<WorkerNodeResponse['transportMode']>;
export type WorkflowNodeType = NonNullable<WorkflowDagNodePayload['type']>;
export type WorkflowJoinPolicy = NonNullable<WorkflowDagNodePayload['joinPolicy']>;
export type ConditionMatchMode = NonNullable<WorkflowDagNodePayload['matchMode']>;
export type ConditionExpressionType = NonNullable<WorkflowConditionBranchPayload['expressionType']>;
export type WorkflowFailurePolicy = NonNullable<WorkflowDefinitionResponse['failurePolicy']>;
export type WorkflowRevisionAction = NonNullable<WorkflowRevisionSummaryResponse['action']>;
export type WorkflowRunStatus = NonNullable<WorkflowRunResponse['status']>;
export type WorkflowNodeRunStatus = NonNullable<WorkflowNodeRunResponse['status']>;

export interface PageResult<T> {
  page: number;
  size: number;
  total: number;
  items: T[];
}

export const JOB_PERMISSIONS = {
  READ: 'ateng-job:read',
  LOG_READ: 'ateng-job:log:read',
  DEFINITION_WRITE: 'ateng-job:definition:write',
  EXECUTION_TRIGGER: 'ateng-job:execution:trigger',
  EXECUTION_CANCEL: 'ateng-job:execution:cancel',
  TENANT_ADMIN: 'ateng-job:tenant:admin',
} as const;

export type JobPermissionCode = (typeof JOB_PERMISSIONS)[keyof typeof JOB_PERMISSIONS];

export interface TriggerConfigPayload {
  cron?: string;
  zoneId?: string;
  intervalMs?: number;
  delayMs?: number;
}
