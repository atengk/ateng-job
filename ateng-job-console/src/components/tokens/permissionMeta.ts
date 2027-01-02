/**
 * 托管 AccessToken 页面与表单抽屉共享的 6 项权限原子元数据、展示排序与快捷预设。
 *
 * @author Ateng
 * @since 2027-01-01
 */
import { JOB_PERMISSIONS, type JobPermissionCode } from '../../api/types';

export interface AccessTokenPermissionMeta {
  code: JobPermissionCode;
  label: string;
  shortLabel: string;
  desc: string;
}

export const ACCESS_TOKEN_PERMISSION_ITEMS: readonly AccessTokenPermissionMeta[] = [
  {
    code: JOB_PERMISSIONS.READ,
    label: '基础只读',
    shortLabel: '读取',
    desc: '浏览任务定义、工作流、执行历史与节点状态',
  },
  {
    code: JOB_PERMISSIONS.LOG_READ,
    label: '日志读取',
    shortLabel: '日志',
    desc: '查看执行日志分页、SSE 实时日志流与日志检索',
  },
  {
    code: JOB_PERMISSIONS.DEFINITION_WRITE,
    label: '定义与配置写入',
    shortLabel: '定义写',
    desc: '新建/编辑/启停/回滚任务定义、工作流与排除日历',
  },
  {
    code: JOB_PERMISSIONS.EXECUTION_TRIGGER,
    label: '手动触发与续跑',
    shortLabel: '触发',
    desc: '触发任务/工作流、重跑执行与续跑失败分片',
  },
  {
    code: JOB_PERMISSIONS.EXECUTION_CANCEL,
    label: '中止执行',
    shortLabel: '取消',
    desc: '取消在途执行实例与工作流运行',
  },
  {
    code: JOB_PERMISSIONS.TENANT_ADMIN,
    label: '全局租户管理',
    shortLabel: '租户管理',
    desc: '跨租户切换与维护 global 公共域资源',
  },
];

export const ALL_JOB_PERMISSION_COUNT = ACCESS_TOKEN_PERMISSION_ITEMS.length;

const PERMISSION_META_MAP = new Map<string, AccessTokenPermissionMeta>(
  ACCESS_TOKEN_PERMISSION_ITEMS.map((item) => [item.code, item]),
);

const PERMISSION_ORDER_MAP = new Map<string, number>(
  ACCESS_TOKEN_PERMISSION_ITEMS.map((item, idx) => [item.code, idx]),
);

export function getPermissionMeta(code: string): AccessTokenPermissionMeta | undefined {
  return PERMISSION_META_MAP.get(code);
}

export function getPermissionShortLabel(code: string): string {
  return PERMISSION_META_MAP.get(code)?.shortLabel ?? code;
}

export function sortPermissionsForDisplay(permissions: readonly string[]): string[] {
  return [...permissions].sort((a, b) => {
    const idxA = PERMISSION_ORDER_MAP.get(a) ?? 99;
    const idxB = PERMISSION_ORDER_MAP.get(b) ?? 99;
    return idxA - idxB;
  });
}

export const ACCESS_TOKEN_PERMISSION_PRESETS: ReadonlyArray<{
  id: string;
  label: string;
  permissions: JobPermissionCode[];
}> = [
  {
    id: 'readonly',
    label: '只读体验',
    permissions: [JOB_PERMISSIONS.READ, JOB_PERMISSIONS.LOG_READ],
  },
  {
    id: 'oncall',
    label: '值班触发',
    permissions: [
      JOB_PERMISSIONS.READ,
      JOB_PERMISSIONS.LOG_READ,
      JOB_PERMISSIONS.EXECUTION_TRIGGER,
      JOB_PERMISSIONS.EXECUTION_CANCEL,
    ],
  },
  {
    id: 'admin',
    label: '全权运维',
    permissions: ACCESS_TOKEN_PERMISSION_ITEMS.map((item) => item.code),
  },
];
