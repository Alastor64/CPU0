#!/usr/bin/env bash
# 为生成的 SystemVerilog 添加纯 Verilator 仿真优化属性。
#
# 用法:
#   scripts/optimize-generated-sv.sh INPUT [OUTPUT]
#
# 省略 OUTPUT 时原地修改。脚本是幂等的，可以重复运行。
#
# Verilator 默认会把 one-hot 中间 wire 内联到每一个使用处。本 CPU 的
# Predictor/Cache 中有多个大型动态移位结果被大量 Mux1H 使用，内联后会在
# 生成的 C++ 中反复执行通用宽位移，导致正确性仿真出现 wall-clock TLE。
# public_flat_rd 让 Verilator 保留一个只读公共变量，从而每个周期只计算一次；
# 它只是 Verilator 元注释，Yosys 会忽略，不会改变综合网表或硬件性能。
set -euo pipefail

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
  echo "用法: $0 INPUT [OUTPUT]" >&2
  exit 2
fi

input=$1
output=${2:-$1}
if [ ! -f "$input" ]; then
  echo "optimize-generated-sv.sh: 输入文件不存在：$input" >&2
  exit 2
fi

tmp=$(mktemp "${output}.tmp.XXXXXX")
trap 'rm -f -- "$tmp"' EXIT

# 只处理当前生成器会直接写成一行的动态移位 wire。先保存等号左侧的完整声明，
# 再把属性放在变量名和等号之间，这是 Verilator 要求的属性语法位置。
awk '
  /^[[:space:]]*wire[[:space:]]/ && index($0, "<<") && !index($0, "public_flat_rd") {
    eq = index($0, "=")
    if (eq > 0) {
      lhs = substr($0, 1, eq - 1)
      sub(/[[:space:]]+$/, "", lhs)
      print lhs " /* verilator public_flat_rd */ " substr($0, eq)
      count++
      next
    }
  }
  { print }
  END {
    if (count)
      printf "[sv-opt] annotated %d dynamic-shift wires\n", count > "/dev/stderr"
    else
      print "[sv-opt] already optimized; no changes" > "/dev/stderr"
  }
' "$input" > "$tmp"

mv -- "$tmp" "$output"
trap - EXIT
