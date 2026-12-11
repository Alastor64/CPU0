#!/usr/bin/env bash
# 只测量当前 CPU 的综合面积，不编译或运行任何仿真用例。
#
# 用法:
#   scripts/area.sh
#   scripts/area.sh --mode diagnose
#   scripts/area.sh --clock-period 2.0
#   scripts/area.sh --rtl v0/build/evaluate/generated/student_top.sv
#   scripts/area.sh --reuse
#
# 环境变量:
#   RISC_V_CPU_2026_DIR  课程框架目录，默认同级目录 RISC-V-CPU-2026
set -euo pipefail

scripts_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=env.sh
source "$scripts_dir/env.sh"

repo_root=$(cd -- "$scripts_dir/.." && pwd)
framework=${RISC_V_CPU_2026_DIR:-"$repo_root/../RISC-V-CPU-2026"}
out="$repo_root/v0/build/area"
generated_dir="$out/generated"
synth_dir="$out/synth"
log_dir="$out/logs"
filelist="$generated_dir/filelist.f"

mode=opt
clock_period_ns=2.0
reuse=0
rtl=

usage() {
  sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'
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
    --rtl)
      require_value "$@"
      rtl=$2
      shift 2
      ;;
    --reuse)
      reuse=1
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
if ! python3 -c '
import math
import sys
value = float(sys.argv[1])
raise SystemExit(0 if math.isfinite(value) and value > 0 else 1)
' "$clock_period_ns" 2>/dev/null; then
  echo "--clock-period must be a finite positive number in ns" >&2
  exit 2
fi
if [ -n "$rtl" ] && [ "$reuse" -eq 1 ]; then
  echo "--rtl and --reuse cannot be used together" >&2
  exit 2
fi
if [ ! -f "$framework/scripts/synth.py" ]; then
  echo "framework synthesis entry not found: $framework/scripts/synth.py" >&2
  exit 2
fi
framework=$(cd -- "$framework" && pwd)

mkdir -p -- "$generated_dir" "$log_dir"

if [ -n "$rtl" ]; then
  if [ ! -f "$rtl" ]; then
    echo "--rtl file not found: $rtl" >&2
    exit 2
  fi
  rtl=$(realpath -- "$rtl")
  echo "[area] 复用 RTL: $rtl"
elif [ "$reuse" -eq 0 ]; then
  echo "[area] 从 Chisel 生成 RTL"
  "$scripts_dir/gen.sh" v0 generate.Generate "$generated_dir" \
    2>&1 | tee "$log_dir/generate.log"
  rtl="$generated_dir/student_top.sv"
else
  rtl="$generated_dir/student_top.sv"
  if [ ! -f "$rtl" ]; then
    echo "--reuse requires an existing RTL file: $rtl" >&2
    exit 2
  fi
  echo "[area] 复用 RTL: $rtl"
fi

# 课程框架按 filelist 所在目录解析相对路径；这里写绝对路径，允许直接测量
# 其他脚本已经生成的 RTL，而不用复制或覆盖它们的构建目录。
printf '%s\n' "$rtl" > "$filelist"

echo "[area] 综合模式: $mode"
echo "[area] 目标周期: ${clock_period_ns} ns"
echo "[area] 输出目录: $synth_dir/$mode"
if ! "$MAKE" -C "$framework" synth \
  FILELIST="$filelist" \
  SYNTH_OUT="$synth_dir" \
  MODE="$mode" \
  CLOCK_PERIOD_NS="$clock_period_ns" \
  APPIMAGE= 2>&1 | tee "$log_dir/synth.log"; then
  echo "[area] 综合失败；完整日志: $log_dir/synth.log" >&2
  exit 1
fi

report="$synth_dir/$mode/report.json"
if [ ! -f "$report" ]; then
  echo "[area] 综合结束但未生成报告: $report" >&2
  exit 1
fi

python3 - "$report" "$synth_dir/$mode/report.txt" <<'PY'
import json
import sys

report_path, text_path = sys.argv[1:3]
with open(report_path, encoding="utf-8") as stream:
    area = json.load(stream)["area"]

print()
print("=== Area summary ===")
print(f"Total:          {area['area_um2']:,.3f} um^2")
print(f"Combinational:  {area['combinational_area_um2']:,.3f} um^2")
print(f"Sequential:     {area['sequential_area_um2']:,.3f} um^2")
print(f"SRAM:           {area['sram_area_um2']:,.3f} um^2")
print()
print(f"Report: {text_path}")
PY
