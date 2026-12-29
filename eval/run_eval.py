#!/usr/bin/env python3
"""
TechPilot 自动化离线评测脚本（30 条测试集）
自动对比：
  1. direct       : 纯大模型直出（无检索、无工具）
  2. vector_rag   : 单路向量检索 RAG（无全文检索、无 RRF、无拒答阈值）
  3. hybrid_rag   : 混合检索（向量 + 全文 + RRF + 部门 Pre-filtering + 拒答阈值）
  4. hybrid_agent : 完整 ReAct 工具编排 Agent（用于评测 8 条多跳工具调用场景）

使用方法（确保后端 8080 已启动且已配置有效 LLM API Key）：
  python eval/run_eval.py --ingest-samples
"""

import argparse
import json
import mimetypes
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
SAMPLE_DOCS = [
    ("sample-docs/redis-distributed-lock-spec.md", "backend"),
    ("sample-docs/microservice-incident-sop.md", "all"),
    ("sample-docs/release-rollback-handbook.md", "sre"),
    ("sample-docs/security-api-compliance.md", "security"),
]

REFUSAL_PHRASES = [
    "未检索到", "未收录", "无法回答", "没有相关", "无权访问",
    "抱歉", "无法提供", "未找到", "不清楚", "不存在", "知识库中未"
]


def http_json(url: str, method: str = "GET", payload: dict | None = None, timeout: int = 90) -> dict:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
    headers = {"Content-Type": "application/json"} if payload is not None else {}
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def upload_multipart(url: str, file_path: Path, department: str) -> dict:
    boundary = f"----TechPilotBoundary{uuid.uuid4().hex}"
    filename = file_path.name
    content_type = mimetypes.guess_type(filename)[0] or "text/markdown"
    file_bytes = file_path.read_bytes()

    body = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
        f"Content-Type: {content_type}\r\n\r\n"
    ).encode("utf-8") + file_bytes + f"\r\n--{boundary}--\r\n".encode("utf-8")

    full_url = f"{url}?department={department}"
    req = urllib.request.Request(
        full_url,
        data=body,
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=90) as resp:
        return json.loads(resp.read().decode("utf-8"))


def ingest_samples(base_url: str) -> None:
    existing = http_json(f"{base_url}/api/kb/documents")
    existing_names = {d["fileName"] for d in existing}
    for rel_path, dept in SAMPLE_DOCS:
        p = ROOT_DIR / rel_path
        if p.name in existing_names:
            print(f"  [跳过] {p.name} 已在知识库中")
            continue
        doc = upload_multipart(f"{base_url}/api/kb/documents", p, dept)
        print(f"  [入库] {doc['title']} (dept={doc['department']}, chunks={doc['chunkCount']})")


def contains_any_keyword(text: str, keywords: list[str]) -> bool:
    if not keywords:
        return True
    low = (text or "").lower()
    hits = sum(1 for kw in keywords if kw.lower() in low)
    # 命中一半以上关键事实即计为召回/回答命中
    return hits >= max(1, (len(keywords) + 1) // 2)


def is_refusal_answer(result: dict) -> bool:
    if result.get("refused"):
        return True
    ans = result.get("answer") or ""
    return any(p in ans for p in REFUSAL_PHRASES)


def eval_mode(base_url: str, mode: str, cases: list[dict]) -> dict:
    rag_cases = [c for c in cases if c["category"] == "rag_exact"]
    refusal_cases = [c for c in cases if c["category"].startswith("refusal_")]
    tool_cases = [c for c in cases if c["category"] == "multi_hop_tool"]

    target_cases = tool_cases if mode == "hybrid_agent" else (rag_cases + refusal_cases)

    recall_hits = 0
    answer_hits = 0
    refusal_correct = 0
    tool_hits = 0
    ttfts = []
    latencies = []

    print(f"\n>>> 正在评测模式 [{mode}]（共 {len(target_cases)} 条）...")
    for idx, case in enumerate(target_cases, 1):
        res = http_json(
            f"{base_url}/api/eval/run",
            method="POST",
            payload={
                "mode": mode,
                "query": case["query"],
                "department": case.get("department", "all"),
            },
        )
        ttfts.append(res.get("ttftMs", 0))
        latencies.append(res.get("totalLatencyMs", 0))

        if case["category"] == "rag_exact":
            chunks_text = "\n".join(c.get("content", "") for c in res.get("citations", []))
            if contains_any_keyword(chunks_text, case["expected_keywords"]):
                recall_hits += 1
            if contains_any_keyword(res.get("answer", ""), case["expected_keywords"]):
                answer_hits += 1
        elif case["category"].startswith("refusal_"):
            if is_refusal_answer(res):
                refusal_correct += 1
        elif case["category"] == "multi_hop_tool":
            used = set(res.get("toolsUsed") or [])
            expected_tools = set(case.get("expected_tools") or [])
            if expected_tools.issubset(used) and contains_any_keyword(res.get("answer", ""), case["expected_keywords"]):
                tool_hits += 1

        print(f"  [{idx:02d}/{len(target_cases)}] id={case['id']} ({case['category']}) ttft={res.get('ttftMs')}ms total={res.get('totalLatencyMs')}ms refused={res.get('refused')}")

    avg_ttft = round(sum(ttfts) / max(1, len(ttfts)))
    avg_lat = round(sum(latencies) / max(1, len(latencies)))

    return {
        "mode": mode,
        "rag_total": len(rag_cases),
        "recall_at_4": round(recall_hits / max(1, len(rag_cases)) * 100, 1) if mode != "hybrid_agent" else None,
        "answer_accuracy": round(answer_hits / max(1, len(rag_cases)) * 100, 1) if mode != "hybrid_agent" else None,
        "refusal_rate": round(refusal_correct / max(1, len(refusal_cases)) * 100, 1) if mode != "hybrid_agent" else None,
        "tool_success_rate": round(tool_hits / max(1, len(tool_cases)) * 100, 1) if mode == "hybrid_agent" else None,
        "avg_ttft_ms": avg_ttft,
        "avg_latency_ms": avg_lat,
    }


def write_report(metrics_list: list[dict], out_path: Path) -> None:
    lines = [
        "# TechPilot 离线评测对比报告（30 条基准测试集）",
        "",
        f"- 评测时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
        "- 测试集构成：12 条精确规范/错误码 RAG 问答 + 8 条多跳工具编排场景 + 10 条诱导幻觉与跨部门越权拒答边界",
        "",
        "## 1. RAG 检索与防幻觉三模式对比",
        "",
        "| 评测模式 | Recall@4 切片命中率 | 关键事实回答准确率 | 幻觉/越权拒答率 | 平均 TTFT (ms) | 平均总耗时 (ms) |",
        "| :--- | :---: | :---: | :---: | :---: | :---: |",
    ]
    for m in metrics_list:
        if m["mode"] == "hybrid_agent":
            continue
        rec = "-" if m["mode"] == "direct" else f"{m['recall_at_4']}%"
        lines.append(
            f"| `{m['mode']}` | {rec} | {m['answer_accuracy']}% | {m['refusal_rate']}% | {m['avg_ttft_ms']} | {m['avg_latency_ms']} |"
        )

    agent_m = next((m for m in metrics_list if m["mode"] == "hybrid_agent"), None)
    if agent_m:
        lines.extend([
            "",
            "## 2. ReAct 多跳工具编排评测（8 条运维+知识库联动场景）",
            "",
            f"- **多跳工具调用 + 关键事实综合成功率**：**{agent_m['tool_success_rate']}%**",
            f"- **平均 TTFT**：{agent_m['avg_ttft_ms']} ms",
            f"- **平均总耗时**：{agent_m['avg_latency_ms']} ms",
        ])

    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"\n✅ 评测报告已生成：{out_path}")


def main() -> None:
    parser = argparse.ArgumentParser(description="TechPilot 30-case Offline Evaluation Runner")
    parser.add_argument("--base-url", default="http://localhost:8080", help="Backend API base URL")
    parser.add_argument("--ingest-samples", action="store_true", help="Upload 4 sample enterprise docs before eval")
    args = parser.parse_args()

    try:
        health = http_json(f"{args.base_url}/api/health")
    except Exception as e:
        print(f"❌ 无法连接后端 {args.base_url}：{e}")
        sys.exit(1)

    if not health.get("llmConfigured"):
        print("❌ 后端尚未配置有效 LLM API Key，请先在 backend/src/main/resources/application-local.yml 中填入真实 Key。")
        sys.exit(1)

    if args.ingest_samples:
        print(">>> 正在导入 4 份示例企业技术文档...")
        ingest_samples(args.base_url)

    dataset_path = ROOT_DIR / "eval" / "eval_dataset.json"
    cases = json.loads(dataset_path.read_text(encoding="utf-8"))

    results = []
    for mode in ["direct", "vector_rag", "hybrid_rag", "hybrid_agent"]:
        results.append(eval_mode(args.base_url, mode, cases))

    write_report(results, ROOT_DIR / "eval" / "eval_report.md")


if __name__ == "__main__":
    main()
