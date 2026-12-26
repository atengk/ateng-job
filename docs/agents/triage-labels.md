# 分诊标签词表 (Triage Labels)

工程技能以五个标准分诊角色进行协作。本文件维护这些标准角色与本仓库实际标签名之间的映射关系。

| Label in mattpocock/skills | Label in our tracker | 含义 |
| --- | --- | --- |
| `needs-triage` | `needs-triage` | 待维护者评估分诊 |
| `needs-info` | `needs-info` | 等待提报人补充信息 |
| `ready-for-agent` | `ready-for-agent` | 规格完备，可交由 Agent 自主实现 |
| `ready-for-human` | `ready-for-human` | 需要人工实现 |
| `wontfix` | `wontfix` | 不予处理 |

当技能提到某一分诊角色（例如“应用适合 Agent 实现的标签”）时，统一使用上表“Label in our tracker”列中对应的标签字符串。

若后续仓库标签命名有调整，直接修改“Label in our tracker”列即可。
