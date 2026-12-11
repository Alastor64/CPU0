#!/usr/bin/env bash
# 对当前 Chisel CPU 做一次完整评测：
#   1. 生成 SystemVerilog，并编译课程框架使用的 Verilator 仿真器；
#   2. 运行全部 correctness_*；默认不跳过 correctness_qsort / correctness_pi；
#   3. 运行全部 perf_*，计算每个测试点的 IPC 与 GEOMEAN；
#   4. 使用助教框架的 Yosys + FakeRAM + ASAP7 + OpenSTA 流程报告面积和频率；
#   5. 把结果汇总到 v0/build/evaluate/summary.txt 与 summary.json。
#
# 用法:
#   scripts/evaluate.sh
#   scripts/evaluate.sh --mode diagnose
#   scripts/evaluate.sh --max-cycles 50000000 --jobs 8
#   scripts/evaluate.sh --reuse
#   scripts/evaluate.sh --skip-correctness  # 只快速迭代 IPC 与面积
#   scripts/evaluate.sh --skip-area         # 只看正确性与 IPC
#
# 可调参数:
#   --mode opt|diagnose  综合模式，默认 opt（官方面积口径）
#   --clock-period NS    目标时钟周期，默认 2.0 ns
#   --max-cycles N       单个用例的周期上限，默认 20000000
#   --latency N          测试台响应延迟，默认 10
#   --jobs N             仿真器编译并行任务数，默认 4
#   --reuse              复用已有的 RTL 和仿真器，不重新生成、编译
#   --skip-correctness   不运行 correctness_*；默认全部运行
#   --skip-area          不运行综合；默认运行
#   -h, --help           显示帮助
#
# 环境变量:
#   RISC_V_CPU_2026_DIR  课程框架目录，默认同级目录 RISC-V-CPU-2026
set -uo pipefail

scripts_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=env.sh
source "$scripts_dir/env.sh"

repo_root=$(cd -- "$scripts_dir/.." && pwd)
framework=${RISC_V_CPU_2026_DIR:-"$repo_root/../RISC-V-CPU-2026"}
out="$repo_root/v0/build/evaluate"
generated_dir="$out/generated"
filelist="$generated_dir/filelist.f"
build_dir="$out/sim"
log_dir="$out/logs"
correctness_log_dir="$log_dir/correctness"
perf_log_dir="$log_dir/perf"
synth_dir="$out/synth"

mode=opt
clock_period_ns=2.0
max_cycles=20000000
latency=10
jobs=4
reuse=0
run_correctness=1
run_area=1

usage() {
  sed -n '2,29p' "$0" | sed 's/^# \{0,1\}//'
}

require_value() {
  if [ "$#" -lt 2 ]; then
    echo "$1 requires a value" >&2
    exit 2
  fi
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --mode)
      require_value "$@"
      mode=$2
      shift 2
      ;;
    --clock-period)
      require_value "$@"
      clock_period_ns=$2
      shift 2
      ;;
    --max-cycles)
      require_value "$@"
      max_cycles=$2
      shift 2
      ;;
    --latency)
      require_value "$@"
      latency=$2
      shift 2
      ;;
    --jobs)
      require_value "$@"
      jobs=$2
      shift 2
      ;;
    --reuse)
      reuse=1
      shift
      ;;
    --skip-correctness)
      run_correctness=0
      shift
      ;;
    --skip-area)
      run_area=0
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "unknown argument: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

case "$mode" in
  opt|diagnose) ;;
  *)
    echo "--mode must be opt or diagnose, got: $mode" >&2
    exit 2
    ;;
esac
case "$max_cycles" in
  *[!0-9]*|'')
    echo "--max-cycles must be a positive integer" >&2
    exit 2
    ;;
esac
if [ "$max_cycles" -lt 1 ]; then
  echo "--max-cycles must be a positive integer" >&2
  exit 2
fi
case "$latency" in
  *[!0-9]*|'')
    echo "--latency must be a positive integer" >&2
    exit 2
    ;;
esac
if [ "$latency" -lt 1 ]; then
  echo "--latency must be a positive integer" >&2
  exit 2
fi
case "$jobs" in
  *[!0-9]*|'')
    echo "--jobs must be a positive integer" >&2
    exit 2
    ;;
esac
if [ "$jobs" -lt 1 ]; then
  echo "--jobs must be a positive integer" >&2
  exit 2
fi
if ! python3 -c '
import math
import sys
value = float(sys.argv[1])
raise SystemExit(0 if math.isfinite(value) and value > 0 else 1)
' "$clock_period_ns" 2>/dev/null; then
  echo "--clock-period must be a finite positive number in ns" >&2
  exit 2
fi

if [ ! -d "$framework/testcases" ]; then
  echo "framework testcases not found: $framework/testcases" >&2
  exit 2
fi
framework=$(cd -- "$framework" && pwd)

mkdir -p -- "$generated_dir" "$log_dir" "$correctness_log_dir" "$perf_log_dir"

# 所有外部命令的输出同时显示并保存，便于失败后定位；返回的仍是命令自身的
# 状态，而不是 tee 的状态。
run_logged() {
  local log=$1
  shift
  local status=0
  "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  return "$status"
}

if [ "$reuse" -eq 0 ]; then
  echo "[evaluate] 1/4 生成 Chisel RTL"
  if ! run_logged "$log_dir/generate.log" \
    "$scripts_dir/gen.sh" v0 generate.Generate "$generated_dir"; then
    echo "[evaluate] RTL 生成失败" >&2
    exit 1
  fi

  printf 'student_top.sv\n' > "$filelist"
  echo "[evaluate] 2/4 编译 Verilator 仿真器"
  if ! run_logged "$log_dir/build.log" \
    "$MAKE" -C "$framework" build \
      FILELIST="$filelist" \
      BUILD="$build_dir" \
      JOBS="$jobs" \
      BUILD_MAKE="$MAKE" \
      APPIMAGE=; then
    echo "[evaluate] 仿真器编译失败" >&2
    exit 1
  fi
else
  if [ ! -f "$generated_dir/student_top.sv" ] || [ ! -x "$build_dir/sim" ]; then
    echo "--reuse 要求以下产物已存在：" >&2
    echo "  $generated_dir/student_top.sv" >&2
    echo "  $build_dir/sim" >&2
    exit 2
  fi
  printf 'student_top.sv\n' > "$filelist"
  echo "[evaluate] 复用 $build_dir/sim"
fi

sim="$build_dir/sim"
if [ ! -x "$sim" ]; then
  echo "[evaluate] 找不到可执行仿真器: $sim" >&2
  exit 1
fi

mapfile -t correctness_cases < <(
  find "$framework/testcases" -mindepth 1 -maxdepth 1 -type d \
    -name 'correctness_*' -printf '%f\n' | sort
)
mapfile -t perf_cases < <(
  find "$framework/testcases" -mindepth 1 -maxdepth 1 -type d \
    -name 'perf_*' -printf '%f\n' | sort
)

if [ "${#perf_cases[@]}" -eq 0 ]; then
  echo "[evaluate] 课程框架中没有任何 perf_* 用例" >&2
  exit 2
fi

if [ "$run_correctness" -eq 1 ]; then
  echo "[evaluate] 运行 ${#correctness_cases[@]} 个 correctness 用例"
  echo "[evaluate] 慢用例 correctness_qsort 与 correctness_pi 已包含，不跳过"
  for testcase in "${correctness_cases[@]}"; do
    echo "===== $testcase ====="
    if ! run_logged "$correctness_log_dir/$testcase.log" \
      python3 -u "$framework/scripts/testcase.py" \
        --kind correctness \
        --testcases "$framework/testcases" \
        --max-cycles "$max_cycles" \
        --latency "$latency" \
        --sim "$sim" \
        --case "$testcase"; then
      echo "[evaluate] $testcase 未通过；继续运行其他阶段" >&2
    fi
  done
fi

echo "[evaluate] 运行 ${#perf_cases[@]} 个 perf 用例并计算 IPC"
for testcase in "${perf_cases[@]}"; do
  echo "===== $testcase ====="
  if ! run_logged "$perf_log_dir/$testcase.log" \
    python3 -u "$framework/scripts/testcase.py" \
      --kind perf \
      --testcases "$framework/testcases" \
      --max-cycles "$max_cycles" \
      --latency "$latency" \
      --sim "$sim" \
      --case "$testcase"; then
    echo "[evaluate] $testcase 未通过；继续运行其他阶段" >&2
  fi
done

area_status=skipped
if [ "$run_area" -eq 1 ]; then
  echo "[evaluate] 使用 $mode 模式综合并统计面积"
  if run_logged "$log_dir/synth.log" \
    "$MAKE" -C "$framework" synth \
      FILELIST="$filelist" \
      SYNTH_OUT="$synth_dir" \
      MODE="$mode" \
      CLOCK_PERIOD_NS="$clock_period_ns" \
      APPIMAGE=; then
    area_status=passed
  else
    area_status=failed
    echo "[evaluate] 综合失败；仍会汇总已生成的结果" >&2
  fi
fi

echo "[evaluate] 汇总报告"
python3 - "$out" "$run_correctness" "$run_area" "$area_status" "$mode" <<'PY'
import json
import math
from pathlib import Path
import re
import sys

out = Path(sys.argv[1])
run_correctness = sys.argv[2] == "1"
run_area = sys.argv[3] == "1"
area_status = sys.argv[4]
mode = sys.argv[5]
correctness_dir = out / "logs" / "correctness"
perf_dir = out / "logs" / "perf"


def read_log(path):
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


correctness = []
if run_correctness:
    for log in sorted(correctness_dir.glob("correctness_*.log")):
        text = read_log(log)
        correctness.append({
            "name": log.stem,
            "status": "passed" if re.search(r"(?m)^PASS(?:\s|$)", text) else "failed",
        })

performance = []
for log in sorted(perf_dir.glob("perf_*.log")):
    text = read_log(log)
    row = None
    for line in text.splitlines():
        fields = line.split()
        if len(fields) >= 4 and fields[0] == log.stem:
            try:
                row = {
                    "name": log.stem,
                    "instructions": int(fields[1]),
                    "cycles": int(fields[2]),
                    "ipc": float(fields[3]),
                    "status": "passed",
                }
            except ValueError:
                pass
            break
    performance.append(row or {"name": log.stem, "status": "failed"})

passed_correctness = sum(case["status"] == "passed" for case in correctness)
passed_performance = [case for case in performance if case["status"] == "passed"]
ipc_values = [case["ipc"] for case in passed_performance if case["ipc"] > 0]
geomean = math.exp(sum(math.log(value) for value in ipc_values) / len(ipc_values)) \
    if ipc_values else None

area = None
area_report = out / "synth" / mode / "report.json"
if area_report.is_file():
    try:
        report = json.loads(area_report.read_text(encoding="utf-8"))
        area = {
            "mode": report["mode"],
            "total_area_um2": report["area"]["area_um2"],
            "combinational_area_um2": report["area"]["combinational_area_um2"],
            "sequential_area_um2": report["area"]["sequential_area_um2"],
            "sram_area_um2": report["area"]["sram_area_um2"],
            "estimated_fmax_mhz": report["timing"]["estimated_fmax_mhz"],
            "minimum_period_ns": report["timing"]["minimum_period_ns"],
            "report": str(area_report),
        }
    except (OSError, KeyError, json.JSONDecodeError):
        area = None

slow_cases = ("correctness_qsort", "correctness_pi")
correctness_by_name = {case["name"]: case for case in correctness}
slow_included = run_correctness and all(name in correctness_by_name for name in slow_cases)
all_correctness_passed = bool(
    run_correctness and correctness and passed_correctness == len(correctness)
)
all_performance_passed = bool(performance and len(passed_performance) == len(performance))
area_ok = not run_area or (area_status == "passed" and area is not None)
success = all_performance_passed and area_ok
if run_correctness:
    success = success and all_correctness_passed and slow_included

summary = {
    "success": success,
    "correctness": {
        "enabled": run_correctness,
        "passed": passed_correctness,
        "total": len(correctness),
        "slow_cases_included": slow_included,
        "cases": correctness,
    },
    "performance": {
        "complete": bool(all_performance_passed),
        "geomean_ipc": geomean,
        "cases": performance,
    },
    "area": {
        "enabled": run_area,
        "status": area_status,
        "result": area,
    },
    "artifacts": {
        "rtl": str(out / "generated" / "student_top.sv"),
        "simulator": str(out / "sim" / "sim"),
        "logs": str(out / "logs"),
        "synthesis": str(out / "synth"),
    },
}
(out / "summary.json").write_text(
    json.dumps(summary, indent=2, ensure_ascii=False, allow_nan=False) + "\n",
    encoding="utf-8",
)

lines = ["=== CPU evaluation summary ==="]
if run_correctness:
    lines.append(
        f"Correctness: {passed_correctness}/{len(correctness)} passed "
        f"(qsort/pi included: {'yes' if slow_included else 'NO'})"
    )
    failed = [case["name"] for case in correctness if case["status"] != "passed"]
    if failed:
        lines.append("  Failed: " + ", ".join(failed))
else:
    lines.append("Correctness: skipped explicitly")

if geomean is None:
    lines.append("IPC: no benchmark completed successfully")
else:
    suffix = "" if all_performance_passed else " (partial)"
    lines.append(
        f"IPC GEOMEAN: {geomean:.4f} across "
        f"{len(ipc_values)}/{len(performance)} benchmarks{suffix}"
    )
failed_perf = [case["name"] for case in performance if case["status"] != "passed"]
if failed_perf:
    lines.append("  Failed: " + ", ".join(failed_perf))
lines.append("")
lines.append(f"{'benchmark':<24} {'instructions':>14} {'cycles':>14} {'IPC':>10}")
for case in performance:
    if case["status"] == "passed":
        lines.append(
            f"{case['name']:<24} {case['instructions']:>14} "
            f"{case['cycles']:>14} {case['ipc']:>10.4f}"
        )
    else:
        lines.append(f"{case['name']:<24} {'FAILED':>14}")

if not run_area:
    lines += ["", "Area: skipped explicitly"]
elif area is None:
    lines += ["", f"Area: synthesis {area_status}; no complete report was produced"]
else:
    fmax = area["estimated_fmax_mhz"]
    lines += [
        "",
        f"Area mode: {area['mode']}",
        f"Total area: {area['total_area_um2']:,.3f} um^2",
        f"  Combinational: {area['combinational_area_um2']:,.3f} um^2",
        f"  Sequential: {area['sequential_area_um2']:,.3f} um^2",
        f"  SRAM: {area['sram_area_um2']:,.3f} um^2",
        "Estimated Fmax: N/A" if fmax is None else f"Estimated Fmax: {fmax:,.2f} MHz",
    ]

lines += [
    "",
    f"Summary: {out / 'summary.txt'}",
    f"JSON:    {out / 'summary.json'}",
]
text = "\n".join(lines) + "\n"
(out / "summary.txt").write_text(text, encoding="utf-8")
print(text, end="")
raise SystemExit(0 if success else 1)
PY
summary_status=$?

if [ "$summary_status" -eq 0 ]; then
  echo "[evaluate] 全部评测通过"
else
  echo "[evaluate] 评测完成，但存在失败阶段；详见 $out/summary.txt" >&2
fi
exit "$summary_status"
