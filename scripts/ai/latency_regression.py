#!/usr/bin/env python3
"""AI 호출 지연이 출력 토큰 수에 비례하는지 호출 종류별로 회귀분석한다.

입력: ai_call_logs 컬렉션을 내보낸 JSON Lines(한 줄에 문서 하나) 또는 JSON 배열.
필요한 필드: callType, latencyMs, completionTokens (success=false인 호출은 제외한다).

    mongoexport --db forday --collection ai_call_logs \
      --query '{"success":true,"latencyMs":{"$ne":null},"completionTokens":{"$ne":null}}' \
      --fields callType,latencyMs,promptTokens,completionTokens --out ai_call_logs.jsonl
    python -I scripts/ai/latency_regression.py ai_call_logs.jsonl

출력: 호출 종류별 표본 수, 지연 p50/p95, 지연 = 절편 + 기울기 x 출력토큰 회귀(기울기는 토큰 1개당 ms),
결정계수 R². 표준 라이브러리만 쓴다.

해석 주의: 표본이 적으면(기본 30건 미만) R²가 우연히 높게 나온다. 그 경우 "표본 부족"으로 표시한다.
상관은 인과가 아니다 - 출력 토큰이 많은 요청이 프롬프트도 길 수 있으니 promptTokens와 함께 본다.
"""
import json
import statistics
import sys
from collections import defaultdict

MIN_SAMPLES = 30


def load(path):
    with open(path, encoding="utf-8") as f:
        text = f.read().strip()
    if text.startswith("["):
        return json.loads(text)
    return [json.loads(line) for line in text.splitlines() if line.strip()]


def percentile(sorted_values, p):
    if not sorted_values:
        return float("nan")
    k = (len(sorted_values) - 1) * p
    lo, hi = int(k), min(int(k) + 1, len(sorted_values) - 1)
    return sorted_values[lo] + (sorted_values[hi] - sorted_values[lo]) * (k - lo)


def regress(xs, ys):
    """최소제곱 직선과 R². 점이 2개 미만이거나 x가 전부 같으면 None."""
    if len(xs) < 2 or len(set(xs)) < 2:
        return None
    slope, intercept = statistics.linear_regression(xs, ys)
    mean_y = statistics.fmean(ys)
    ss_tot = sum((y - mean_y) ** 2 for y in ys)
    ss_res = sum((y - (intercept + slope * x)) ** 2 for x, y in zip(xs, ys))
    r2 = 1 - ss_res / ss_tot if ss_tot else float("nan")
    return slope, intercept, r2


def main(path):
    groups = defaultdict(list)
    skipped = 0
    for doc in load(path):
        lat, tok = doc.get("latencyMs"), doc.get("completionTokens")
        if lat is None or tok is None:
            skipped += 1
            continue
        groups[doc.get("callType", "UNKNOWN")].append((tok, lat))

    print(f"입력 문서 중 지표 없음(제외): {skipped}건\n")
    for call_type, pairs in sorted(groups.items()):
        xs = [p[0] for p in pairs]
        ys = [p[1] for p in pairs]
        lat_sorted = sorted(ys)
        print(f"[{call_type}] n={len(pairs)}")
        print(f"  지연(ms)  p50={percentile(lat_sorted, .5):.0f}  p95={percentile(lat_sorted, .95):.0f}"
              f"  평균={statistics.fmean(ys):.0f}")
        print(f"  출력토큰  평균={statistics.fmean(xs):.1f}  최소={min(xs)}  최대={max(xs)}")
        result = regress(xs, ys)
        if result is None:
            print("  회귀: 계산 불가 (표본 2개 미만이거나 출력 토큰이 전부 같음)")
        else:
            slope, intercept, r2 = result
            note = "" if len(pairs) >= MIN_SAMPLES else f"  <- 표본 부족(n<{MIN_SAMPLES}), 참고만"
            print(f"  회귀: 지연 = {intercept:.0f}ms + {slope:.1f}ms x 출력토큰   R²={r2:.2f}{note}")
        print()


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    main(sys.argv[1])
