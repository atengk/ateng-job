#!/usr/bin/env bash
# ==============================================================================
# 导出 ateng-job 全方言幂等建表 DDL 脚本（供关闭 auto-migrate=false 后交付 DBA 执行）
#
# @author Ateng
# @since 2026-12-27
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

DIALECT="all"
VERSION="all"
OUT_DIR="./ddl"
TO_STDOUT=false
LIST_ONLY=false
FORCE_REBUILD=false
INCLUDE_SERVER_AUTH=false

print_help() {
  cat <<'EOF'
用法: bash scripts/export-ddl.sh [选项]

选项:
  --dialect <name|all>                         目标方言（postgresql|mysql|mariadb|dm8|kingbase|oracle|h2|sqlite|ansi|<custom>|all，默认 all）
  --version <all|V001|V002|V003|V004|SERVER_AUTH_V001> 导出版本（all=全量核心 V001..V004，SERVER_AUTH_V001=独立服务端托管 AccessToken 专属表，默认 all）
  --include-server-auth                        附加导出独立 ateng-job-server 专属的 SERVER_AUTH_V001 托管 AccessToken DDL
  --out <dir>                                  导出目录（默认 ./ddl）
  --stdout                                     直接输出 SQL 到标准输出（不写文件）
  --list                                       列出全部受支持的数据库方言
  --rebuild                                    强制重新编译所需模块后再导出
  -h, --help                                   显示帮助信息

示例:
  bash scripts/export-ddl.sh --dialect all --out ./ddl
  bash scripts/export-ddl.sh --dialect all --include-server-auth --out ./ddl
  bash scripts/export-ddl.sh --dialect postgresql --version SERVER_AUTH_V001 --stdout
  bash scripts/export-ddl.sh --dialect oracle --out ./ddl
  bash scripts/export-ddl.sh --dialect postgresql --version V004 --stdout
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --dialect)
      if [ -z "${2:-}" ]; then
        echo "[ERROR] --dialect 缺少参数值" >&2
        exit 1
      fi
      DIALECT="$2"
      shift 2
      ;;
    --version)
      if [ -z "${2:-}" ]; then
        echo "[ERROR] --version 缺少参数值" >&2
        exit 1
      fi
      VERSION="$2"
      shift 2
      ;;
    --out)
      if [ -z "${2:-}" ]; then
        echo "[ERROR] --out 缺少目录路径" >&2
        exit 1
      fi
      OUT_DIR="$2"
      shift 2
      ;;
    --stdout)
      TO_STDOUT=true
      shift
      ;;
    --list)
      LIST_ONLY=true
      shift
      ;;
    --rebuild)
      FORCE_REBUILD=true
      shift
      ;;
    --include-server-auth)
      INCLUDE_SERVER_AUTH=true
      shift
      ;;
    -h|--help)
      print_help
      exit 0
      ;;
    *)
      echo "[ERROR] 未知参数: $1" >&2
      print_help >&2
      exit 1
      ;;
  esac
done

STORAGE_CLASSES="${REPO_ROOT}/ateng-job-storage-jdbc/target/classes"
CORE_CLASSES="${REPO_ROOT}/ateng-job-core/target/classes"
SERVER_CLASSES="${REPO_ROOT}/ateng-job-server/target/classes"
NEED_SERVER_AUTH=false
if [ "${INCLUDE_SERVER_AUTH}" = "true" ]; then
  NEED_SERVER_AUTH=true
else
  case "$(printf '%s' "${VERSION}" | tr '[:lower:]' '[:upper:]')" in
    SERVER_AUTH_*) NEED_SERVER_AUTH=true ;;
  esac
fi

if [ "${NEED_SERVER_AUTH}" = "true" ]; then
  if [ "${FORCE_REBUILD}" = "true" ] || [ ! -d "${STORAGE_CLASSES}" ] || [ ! -d "${CORE_CLASSES}" ] || [ ! -d "${SERVER_CLASSES}" ]; then
    echo "[INFO] 正在编译 ateng-job-storage-jdbc 与 ateng-job-server（含 SERVER_AUTH_V001 DDL）..." >&2
    (cd "${REPO_ROOT}" && ./mvnw -B -q -pl ateng-job-server -am compile)
  fi
elif [ "${FORCE_REBUILD}" = "true" ] || [ ! -d "${STORAGE_CLASSES}" ] || [ ! -d "${CORE_CLASSES}" ]; then
  echo "[INFO] 正在编译 ateng-job-storage-jdbc 及其内核依赖..." >&2
  (cd "${REPO_ROOT}" && ./mvnw -B -q -pl ateng-job-storage-jdbc -am compile)
fi

if ! command -v java >/dev/null 2>&1; then
  echo "[ERROR] 未检测到 java 命令，请先配置 JDK 17+ 运行环境。" >&2
  exit 1
fi

# 兼容 Linux/macOS 与 Windows Git Bash 的 Java Classpath 分隔符
CP_SEP=":"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*)
    CP_SEP=";"
    if command -v cygpath >/dev/null 2>&1; then
      STORAGE_CLASSES="$(cygpath -w "${STORAGE_CLASSES}")"
      CORE_CLASSES="$(cygpath -w "${CORE_CLASSES}")"
      SERVER_CLASSES="$(cygpath -w "${SERVER_CLASSES}")"
      if [ "${TO_STDOUT}" = "false" ] && [ "${LIST_ONLY}" = "false" ]; then
        OUT_DIR="$(cygpath -w "${OUT_DIR}")"
      fi
    fi
    ;;
esac

SLF4J_JAR=""
M2_REPO="${MAVEN_REPO_LOCAL:-${HOME}/.m2/repository}"
SLF4J_CANDIDATE="$(find "${M2_REPO}/org/slf4j/slf4j-api" -name 'slf4j-api-*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' ! -name '*-tests.jar' 2>/dev/null | sort -V | tail -n 1 || true)"
if [ -n "${SLF4J_CANDIDATE}" ]; then
  SLF4J_JAR="${SLF4J_CANDIDATE}"
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
      if command -v cygpath >/dev/null 2>&1; then
        SLF4J_JAR="$(cygpath -w "${SLF4J_JAR}")"
      fi
      ;;
  esac
fi

CLASSPATH="${STORAGE_CLASSES}${CP_SEP}${CORE_CLASSES}"
if [ "${NEED_SERVER_AUTH}" = "true" ]; then
  CLASSPATH="${CLASSPATH}${CP_SEP}${SERVER_CLASSES}"
fi
if [ -n "${SLF4J_JAR}" ]; then
  CLASSPATH="${CLASSPATH}${CP_SEP}${SLF4J_JAR}"
fi

EXPORTER_ARGS=()
if [ "${LIST_ONLY}" = "true" ]; then
  EXPORTER_ARGS+=(--list)
elif [ "${TO_STDOUT}" = "true" ]; then
  EXPORTER_ARGS+=(--dialect "${DIALECT}" --version "${VERSION}" --stdout)
  if [ "${INCLUDE_SERVER_AUTH}" = "true" ]; then
    EXPORTER_ARGS+=(--include-server-auth)
  fi
else
  EXPORTER_ARGS+=(--dialect "${DIALECT}" --version "${VERSION}" --out "${OUT_DIR}")
  if [ "${INCLUDE_SERVER_AUTH}" = "true" ]; then
    EXPORTER_ARGS+=(--include-server-auth)
  fi
fi

exec java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "${CLASSPATH}" \
  io.github.atengk.job.storage.jdbc.migration.SchemaDdlExporter "${EXPORTER_ARGS[@]}"
