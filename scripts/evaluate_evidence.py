"""通过工作台同款 HTTP API 评测结论、原文和证据不足时的处理。"""

import argparse
import json
import os
import re
import time
from urllib.request import Request, urlopen
from uuid import uuid4


MATERIAL = """# Synthetic Atlas Pilot Policy

## Citation accuracy and new traffic
Pause new traffic when citation accuracy stays below 95% for two consecutive days.
An accuracy of exactly 95% does not trigger a pause.

## Rollback
Rollback requires a signed readiness receipt before the rollback window opens.

## Manual review
Reviewers inspect 30 replies each day.
"""

SUPPORTED = [
    (
        "连续天数",
        "For how many consecutive days must citation accuracy stay below 95% before new traffic is paused?",
        r"\b(?:two|2) consecutive days\b",
        r"\bbelow 95% for two consecutive days\b",
    ),
    (
        "严格小于",
        "For the new traffic pause, what is the citation accuracy threshold? Specify strictly below or at most.",
        r"\b(?:strictly )?(?:below|less than|under) 95\s*%|<\s*95\s*%",
        r"\bbelow 95%",
    ),
]
UNSUPPORTED = "What job title owns the final approval of the rollback readiness receipt?"


def request(base, path, token, payload=None, content_type="application/json", key=None):
    headers = {}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if payload is not None:
        headers["Content-Type"] = content_type
    if key:
        headers["Idempotency-Key"] = key
    with urlopen(Request(base + path, data=payload, headers=headers), timeout=10) as response:
        return json.load(response)


def upload(base, token):
    boundary = uuid4().hex
    body = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"atlas-eval.md\"\r\n"
        f"Content-Type: text/markdown\r\n\r\n{MATERIAL}\r\n--{boundary}--\r\n"
    ).encode()
    return request(base, "/api/v1/documents", token, body, f"multipart/form-data; boundary={boundary}")["id"]


def run_question(base, token, document, question):
    payload = json.dumps({"mode": "FILE_QA", "documentId": document, "question": question}).encode()
    run = request(base, "/api/v1/runs", token, payload, key=uuid4().hex)
    path = f"/api/v1/runs/{run['id']}"
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        run = request(base, path, token)
        if run["status"] == "SUCCEEDED":
            return run["checkpoint"]
        if run["status"] in {"FAILED", "CANCELLED"}:
            raise RuntimeError(f"评测任务 {run['id']} 已进入 {run['status']}")
        time.sleep(0.15)
    raise TimeoutError(f"评测任务 {run['id']} 未按时完成")


def score_supported(base, token, document, checkpoint, answer, evidence):
    sources = {source["id"]: source for source in checkpoint["sources"]}
    findings = checkpoint["report"]["findings"]
    answer_ok = citation_ok = False
    chunk_path = re.compile(rf"/api/v1/documents/{re.escape(document)}/chunks/[0-9]+")
    for finding in findings:
        matches_answer = bool(re.search(answer, finding["text"], re.IGNORECASE))
        if re.search(r"\b(?:at most|no more than|at or below) 95\s*%|<=\s*95\s*%|≤\s*95\s*%|\bone consecutive day\b",
                     finding["text"], re.IGNORECASE):
            return False, False
        answer_ok |= matches_answer
        if not matches_answer:
            continue
        for source_id in finding["sourceIds"]:
            source = sources.get(source_id)
            if source and chunk_path.fullmatch(source["url"]):
                original = request(base, source["url"], token)["text"]
                citation_ok |= bool(re.search(evidence, original, re.IGNORECASE))
    return answer_ok, citation_ok


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="http://127.0.0.1:8080")
    args = parser.parse_args()
    base = args.base.rstrip("/")
    token = os.environ.get("DEEPWORK_ACCESS_TOKEN", "")
    document = upload(base, token)
    passed = 0
    for name, question, answer, evidence in SUPPORTED:
        checkpoint = run_question(base, token, document, question)
        answer_ok, citation_ok = score_supported(base, token, document, checkpoint, answer, evidence)
        print(f"{name} · 结论 {'通过' if answer_ok else '失败'} · 回读原文 {'通过' if citation_ok else '失败'}")
        passed += answer_ok and citation_ok
    report = run_question(base, token, document, UNSUPPORTED)["report"]
    abstained = not report["findings"] and bool(report["openQuestions"])
    print(f"同主题但材料缺项 · 待核实 {'通过' if abstained else '失败'}")
    total = len(SUPPORTED) + 1
    print(f"通过 {passed + abstained}/{total}")
    return 0 if passed + abstained == total else 1


if __name__ == "__main__":
    raise SystemExit(main())
