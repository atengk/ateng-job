#!/usr/bin/env bash
# ==============================================================================
# ateng-job 发布制品清单、BOM 对齐与分级 Enforcer 红线静态门禁校验脚本
#
# 校验项：
#   1. 全仓可发布业务模块清单与 ateng-job-bom/pom.xml 1:1 严格双向一致（零遗漏、零未发布坐标泄漏）；
#   2. 独立发行壳（ateng-job-server）与全部 samples/* 显式跳过 Maven Central 发布；
#   3. 分级 Enforcer 放行权限（allow-netty / allow-cel-deps / allow-plugins / allow-remote-transport）严格限定在 ADR-0010 / ADR-0013 授权白名单；
#   4. 根 POM、BOM、插件父 POM、所有子模块父版本（及可选 benchmarks）版本完全一致。
#
# @author Ateng
# @since 2026-12-30
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
CHECK_BENCHMARKS=true

while [ $# -gt 0 ]; do
  case "$1" in
    --skip-benchmarks-version)
      CHECK_BENCHMARKS=false
      shift
      ;;
    -h|--help)
      echo "用法: bash scripts/verify-release-manifest.sh [--skip-benchmarks-version]"
      exit 0
      ;;
    *)
      echo "[ERROR] 未知参数: $1" >&2
      exit 1
      ;;
  esac
done

PYTHON_BIN=""
for candidate in python3 python; do
  if command -v "${candidate}" >/dev/null 2>&1 && "${candidate}" -c "import sys" >/dev/null 2>&1; then
    PYTHON_BIN="${candidate}"
    break
  fi
done
if [ -z "${PYTHON_BIN}" ]; then
  echo "[ERROR] 未找到可用的 Python 3 解释器。" >&2
  exit 1
fi

"${PYTHON_BIN}" - "${REPO_ROOT}" "${CHECK_BENCHMARKS}" <<'PY'
import pathlib
import sys
import xml.etree.ElementTree as ET

repo_root = pathlib.Path(sys.argv[1]).resolve()
check_benchmarks = sys.argv[2].lower() == "true"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}

def parse_pom(path: pathlib.Path) -> ET.Element:
    return ET.parse(path).getroot()

def text_of(elem: ET.Element, xpath: str, default: str = "") -> str:
    node = elem.find(xpath, NS)
    return node.text.strip() if node is not None and node.text else default

def prop_of(root: ET.Element, name: str, default: str = "") -> str:
    return text_of(root, f"m:properties/m:{name}", default)

def collect_modules(pom_path: pathlib.Path) -> list[pathlib.Path]:
    root = parse_pom(pom_path)
    result = []
    for mod in root.findall("m:modules/m:module", NS):
        if mod.text and mod.text.strip():
            child_pom = (pom_path.parent / mod.text.strip() / "pom.xml").resolve()
            if not child_pom.is_file():
                raise SystemExit(f"[FAIL] 模块 POM 不存在: {child_pom}")
            result.append(child_pom)
            result.extend(collect_modules(child_pom))
    return result

errors: list[str] = []

root_pom_path = repo_root / "pom.xml"
root_pom = parse_pom(root_pom_path)
root_version = text_of(root_pom, "m:version")
if not root_version:
    errors.append("根 pom.xml 缺少 <version>")

all_module_poms = collect_modules(root_pom_path)

publishable_jars: set[str] = set()
non_publishable_must_skip: set[str] = set()

allowed_netty = {"ateng-job-plugin-wakeup-redis", "ateng-job-server"}
allowed_cel_deps = {"ateng-job-plugin-expr-cel", "ateng-job-server"}
allowed_plugins = {"ateng-job-server"}
allowed_remote = {
    "ateng-job-server",
    "ateng-job-worker-spring-boot-starter",
    "sample-distributed-cluster",
    "sample-m3-orchestration",
}

for pom_path in all_module_poms:
    rel = pom_path.relative_to(repo_root).as_posix()
    pom = parse_pom(pom_path)
    artifact_id = text_of(pom, "m:artifactId")
    packaging = text_of(pom, "m:packaging", "jar")
    parent_version = text_of(pom, "m:parent/m:version")
    own_version = text_of(pom, "m:version")
    effective_version = own_version or parent_version

    if effective_version != root_version:
        errors.append(f"版本漂移: {rel} 版本={effective_version}，期望={root_version}")

    skip_publish = prop_of(pom, "ateng.job.publish.skip", "false").lower() == "true"

    # 校验非发布模块（server 与 samples/*）必须跳过 Maven Central 发布
    if artifact_id == "ateng-job-server" or rel.startswith("samples/"):
        non_publishable_must_skip.add(artifact_id)
        if not skip_publish:
            errors.append(f"非发布模块未设置 ateng.job.publish.skip=true: {rel}")
    elif packaging != "pom" and not skip_publish:
        publishable_jars.add(artifact_id)

    # 校验分层 Enforcer 放行权限精准锁死（ADR-0010 / ADR-0013）
    if prop_of(pom, "ateng.job.enforcer.allow-netty", "false").lower() == "true" and artifact_id not in allowed_netty:
        errors.append(f"未经 ADR-0010 授权开启 allow-netty=true: {artifact_id} ({rel})")
    if prop_of(pom, "ateng.job.enforcer.allow-cel-deps", "false").lower() == "true" and artifact_id not in allowed_cel_deps:
        errors.append(f"未经 ADR-0013 授权开启 allow-cel-deps=true: {artifact_id} ({rel})")
    if prop_of(pom, "ateng.job.enforcer.allow-plugins", "false").lower() == "true" and artifact_id not in allowed_plugins:
        errors.append(f"未经 ADR-0010 授权开启 allow-plugins=true: {artifact_id} ({rel})")
    if prop_of(pom, "ateng.job.enforcer.allow-remote-transport", "false").lower() == "true" and artifact_id not in allowed_remote:
        errors.append(f"未经 ADR-0010 授权开启 allow-remote-transport=true: {artifact_id} ({rel})")

# 校验 ateng-job-bom/pom.xml 与可发布模块严格 1:1 双向对齐
bom_path = repo_root / "ateng-job-bom" / "pom.xml"
bom_pom = parse_pom(bom_path)
bom_artifacts = {
    text_of(dep, "m:artifactId")
    for dep in bom_pom.findall("m:dependencyManagement/m:dependencies/m:dependency", NS)
    if text_of(dep, "m:groupId") == "io.github.atengk"
}

missing_in_bom = sorted(publishable_jars - bom_artifacts)
extra_in_bom = sorted(bom_artifacts - publishable_jars)
if missing_in_bom:
    errors.append(f"ateng-job-bom 缺失可发布模块坐标: {missing_in_bom}")
if extra_in_bom:
    errors.append(f"ateng-job-bom 包含非发布或未知坐标: {extra_in_bom}")

# 校验根 POM dependencyManagement 完整托管全部内部模块（含 ateng-job-server）
root_managed = {
    text_of(dep, "m:artifactId")
    for dep in root_pom.findall("m:dependencyManagement/m:dependencies/m:dependency", NS)
    if text_of(dep, "m:groupId") == "io.github.atengk"
}
expected_root_managed = publishable_jars | {"ateng-job-server"}
missing_in_root_dm = sorted(expected_root_managed - root_managed)
if missing_in_root_dm:
    errors.append(f"根 pom.xml dependencyManagement 缺失内部模块托管: {missing_in_root_dm}")

# 校验 benchmarks/pom.xml 版本一致
bench_pom_path = repo_root / "benchmarks" / "pom.xml"
if check_benchmarks and bench_pom_path.is_file():
    bench_pom = parse_pom(bench_pom_path)
    bench_ver = text_of(bench_pom, "m:version")
    bench_dep_ver = prop_of(bench_pom, "ateng-job.version")
    if bench_ver != root_version or bench_dep_ver != root_version:
        errors.append(
            f"benchmarks/pom.xml 版本漂移: version={bench_ver}, ateng-job.version={bench_dep_ver}, 期望={root_version}"
        )

if errors:
    print(f"[FAIL] 发布清单与分级依赖门禁校验发现 {len(errors)} 处问题:", file=sys.stderr)
    for err in errors:
        print(f"  - {err}", file=sys.stderr)
    sys.exit(1)

print(
    f"[OK] 发布清单、BOM 对齐与分级 Enforcer 白名单校验通过: "
    f"version={root_version}, publishableJars={len(publishable_jars)}, "
    f"skippedModules={len(non_publishable_must_skip)}, bomMatched=100%"
)
PY
