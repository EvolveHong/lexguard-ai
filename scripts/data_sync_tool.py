#!/usr/bin/env python3
"""
LexGuard AI 跨平台数据逻辑导出/导入工具（仅使用 Python 标准库，零三方依赖）：
- Elasticsearch (lg_* 索引)：完整保留 mappings、analysis/sharding settings 与全部文档（含 1024 维向量，免重算 Embedding）；
- Neo4j：通过 HTTP Transactional API 无损导出/覆写全部节点（多标签 + 属性）与关系（类型 + 属性），不碰运行中磁盘文件、绝不损库。

用法示例：
  python3 data_sync_tool.py export-es    --es-url http://127.0.0.1:9200 --out es_dump.json.gz
  python3 data_sync_tool.py import-es    --es-url http://127.0.0.1:9200 --in  es_dump.json.gz
  python3 data_sync_tool.py export-neo4j --neo4j-url http://127.0.0.1:7474 --user neo4j --password xxx --out neo4j_dump.json.gz
  python3 data_sync_tool.py import-neo4j --neo4j-url http://127.0.0.1:7474 --user neo4j --password xxx --in  neo4j_dump.json.gz
"""

import argparse
import base64
import gzip
import json
import re
import sys
import urllib.error
import urllib.parse
import urllib.request


SAFE_CYPHER_IDENT = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")


def http_json(url, method="GET", body=None, headers=None, timeout=60):
    req_headers = dict(headers or {})
    data = None
    if body is not None:
        if isinstance(body, (bytes, bytearray)):
            data = body
        elif isinstance(body, str):
            data = body.encode("utf-8")
        else:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json; charset=utf-8")
    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw.strip() else {})
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")
        return e.code, err_body


# ==================== Elasticsearch 逻辑导出 / 导入 ====================

def export_es(es_url, prefix, out_path):
    base = es_url.rstrip("/")
    status, meta = http_json(f"{base}/{urllib.parse.quote(prefix)}*?expand_wildcards=open")
    if status == 404:
        meta = {}
    elif status != 200:
        raise RuntimeError(f"查询 ES 索引元数据失败 (HTTP {status}): {meta}")

    indices_dump = []
    total_docs = 0

    for idx_name in sorted(meta.keys()):
        if idx_name.startswith("."):
            continue
        idx_info = meta[idx_name]
        raw_settings = idx_info.get("settings", {}).get("index", {})
        clean_settings = {}
        for k in ("number_of_shards", "number_of_replicas", "analysis", "refresh_interval"):
            if k in raw_settings:
                clean_settings[k] = raw_settings[k]
        # 2C4G 单节点部署固定 0 副本即可，避免单节点一直处于 yellow
        clean_settings.setdefault("number_of_shards", "1")
        clean_settings["number_of_replicas"] = "0"

        mappings = idx_info.get("mappings", {})
        docs = []

        # 使用 scroll 全量拉取（保留 _id 与 1024 维 embedding 数组）
        s_code, s_resp = http_json(
            f"{base}/{urllib.parse.quote(idx_name)}/_search?scroll=2m",
            method="POST",
            body={"size": 200, "query": {"match_all": {}}},
        )
        if s_code != 200:
            raise RuntimeError(f"滚动导出索引 {idx_name} 失败 (HTTP {s_code}): {s_resp}")

        scroll_id = s_resp.get("_scroll_id")
        try:
            hits = s_resp.get("hits", {}).get("hits", [])
            while hits:
                for h in hits:
                    docs.append({"_id": h["_id"], "_source": h.get("_source", {})})
                if not scroll_id:
                    break
                s_code, s_resp = http_json(
                    f"{base}/_search/scroll",
                    method="POST",
                    body={"scroll": "2m", "scroll_id": scroll_id},
                )
                if s_code != 200:
                    raise RuntimeError(f"继续滚动导出索引 {idx_name} 失败 (HTTP {s_code}): {s_resp}")
                scroll_id = s_resp.get("_scroll_id")
                hits = s_resp.get("hits", {}).get("hits", [])
        finally:
            if scroll_id:
                http_json(f"{base}/_search/scroll", method="DELETE", body={"scroll_id": scroll_id})

        indices_dump.append({
            "index": idx_name,
            "settings": clean_settings,
            "mappings": mappings,
            "docs": docs,
        })
        total_docs += len(docs)
        print(f"  [ES Export] {idx_name}: {len(docs)} docs")

    payload = {"indices": indices_dump}
    with gzip.open(out_path, "wt", encoding="utf-8") as gz:
        json.dump(payload, gz, ensure_ascii=False)
    print(f"ES 导出完成：共 {len(indices_dump)} 个索引、{total_docs} 条文档 -> {out_path}")


def import_es(es_url, in_path, prefix="lg_"):
    base = es_url.rstrip("/")
    with gzip.open(in_path, "rt", encoding="utf-8") as gz:
        payload = json.load(gz)

    # 0. 先清理远端全部同前缀旧索引，保证与本地 1:1 镜像一致（避免残留废弃索引）
    if prefix:
        m_code, m_resp = http_json(f"{base}/{urllib.parse.quote(prefix)}*?expand_wildcards=all")
        if m_code == 200 and isinstance(m_resp, dict):
            for old_idx in sorted(m_resp.keys()):
                if not old_idx.startswith("."):
                    d_code, d_resp = http_json(f"{base}/{urllib.parse.quote(old_idx)}", method="DELETE")
                    if d_code not in (200, 404):
                        raise RuntimeError(f"清理远端旧 ES 索引 {old_idx} 失败 (HTTP {d_code}): {d_resp}")

    indices = payload.get("indices", [])
    total_docs = 0

    for item in indices:
        idx_name = item["index"]
        quoted = urllib.parse.quote(idx_name)

        # 1. 兜底删除同名旧索引（允许 404）
        d_code, d_resp = http_json(f"{base}/{quoted}", method="DELETE")
        if d_code not in (200, 404):
            raise RuntimeError(f"删除远端 ES 索引 {idx_name} 失败 (HTTP {d_code}): {d_resp}")

        # 2. 按原样重建索引 mappings + settings
        create_body = {
            "settings": {"index": item.get("settings", {"number_of_shards": 1, "number_of_replicas": 0})},
            "mappings": item.get("mappings", {}),
        }
        c_code, c_resp = http_json(f"{base}/{quoted}", method="PUT", body=create_body)
        if c_code not in (200, 201):
            raise RuntimeError(f"创建远端 ES 索引 {idx_name} 失败 (HTTP {c_code}): {c_resp}")

        # 3. 按每批 100 条 _bulk 写入（含 1024 维向量，控制单批请求体大小防 2C4G 内存尖峰）
        docs = item.get("docs", [])
        batch_size = 100
        for start in range(0, len(docs), batch_size):
            chunk = docs[start : start + batch_size]
            ndjson_lines = []
            for d in chunk:
                ndjson_lines.append(json.dumps({"index": {"_index": idx_name, "_id": d["_id"]}}, ensure_ascii=False))
                ndjson_lines.append(json.dumps(d.get("_source", {}), ensure_ascii=False))
            ndjson_payload = ("\n".join(ndjson_lines) + "\n").encode("utf-8")
            b_code, b_resp = http_json(
                f"{base}/_bulk",
                method="POST",
                body=ndjson_payload,
                headers={"Content-Type": "application/x-ndjson; charset=utf-8"},
                timeout=120,
            )
            if b_code != 200 or (isinstance(b_resp, dict) and b_resp.get("errors")):
                raise RuntimeError(f"批量写入 ES 索引 {idx_name} 失败 (HTTP {b_code}): {str(b_resp)[:600]}")

        http_json(f"{base}/{quoted}/_refresh", method="POST")
        total_docs += len(docs)
        print(f"  [ES Import] {idx_name}: {len(docs)} docs")

    print(f"ES 覆写导入完成：共 {len(indices)} 个索引、{total_docs} 条文档。")


# ==================== Neo4j 逻辑导出 / 导入 ====================

def neo4j_commit(neo4j_url, user, password, statements):
    base = neo4j_url.rstrip("/")
    token = base64.b64encode(f"{user}:{password}".encode("utf-8")).decode("ascii")
    code, resp = http_json(
        f"{base}/db/neo4j/tx/commit",
        method="POST",
        body={"statements": statements},
        headers={"Authorization": f"Basic {token}"},
        timeout=120,
    )
    if code != 200:
        raise RuntimeError(f"Neo4j HTTP 请求失败 (HTTP {code}): {resp}")
    errors = resp.get("errors", [])
    if errors:
        raise RuntimeError(f"Neo4j Cypher 执行失败: {errors}")
    return resp.get("results", [])


def export_neo4j(neo4j_url, user, password, out_path):
    results = neo4j_commit(
        neo4j_url,
        user,
        password,
        [
            {"statement": "MATCH (n) RETURN elementId(n) AS id, labels(n) AS labels, properties(n) AS props"},
            {
                "statement": (
                    "MATCH (a)-[r]->(b) "
                    "RETURN elementId(a) AS startId, elementId(b) AS endId, type(r) AS relType, properties(r) AS props"
                )
            },
        ],
    )
    nodes = [
        {"id": row["row"][0], "labels": row["row"][1], "props": row["row"][2]}
        for row in results[0].get("data", [])
    ]
    rels = [
        {"startId": row["row"][0], "endId": row["row"][1], "type": row["row"][2], "props": row["row"][3]}
        for row in results[1].get("data", [])
    ]
    with gzip.open(out_path, "wt", encoding="utf-8") as gz:
        json.dump({"nodes": nodes, "rels": rels}, gz, ensure_ascii=False)
    print(f"Neo4j 导出完成：共 {len(nodes)} 个节点、{len(rels)} 条关系 -> {out_path}")


def import_neo4j(neo4j_url, user, password, in_path):
    with gzip.open(in_path, "rt", encoding="utf-8") as gz:
        payload = json.load(gz)

    nodes = payload.get("nodes", [])
    rels = payload.get("rels", [])

    # 1. 清空远端旧图并确保 Entity.entity_key 唯一约束存在
    # 注意：Neo4j 5 禁止在同一个事务里混用数据写操作(DETACH DELETE)与 Schema 变更(CREATE CONSTRAINT)，必须拆成两次提交
    neo4j_commit(neo4j_url, user, password, [{"statement": "MATCH (n) DETACH DELETE n"}])
    neo4j_commit(
        neo4j_url,
        user,
        password,
        [{"statement": "CREATE CONSTRAINT entity_key_unique IF NOT EXISTS FOR (e:Entity) REQUIRE e.entity_key IS UNIQUE"}],
    )

    if not nodes:
        print("Neo4j 覆写导入完成：源库为空，已清空目标图谱。")
        return

    # 2. 按标签组合分批（每批 500 条）创建节点，防止 2C4G Neo4j 128m 事务内存打满
    by_labels = {}
    for n in nodes:
        valid_labels = [lbl for lbl in (n.get("labels") or []) if SAFE_CYPHER_IDENT.match(lbl)]
        key = tuple(sorted(valid_labels))
        props = dict(n.get("props") or {})
        props["__sync_id"] = n["id"]
        by_labels.setdefault(key, []).append(props)

    batch_size = 500
    for lbl_tuple, rows in by_labels.items():
        lbl_clause = ":" + ":".join(lbl_tuple) if lbl_tuple else ""
        for start in range(0, len(rows), batch_size):
            neo4j_commit(
                neo4j_url,
                user,
                password,
                [{
                    "statement": f"UNWIND $rows AS row CREATE (n{lbl_clause}) SET n = row",
                    "parameters": {"rows": rows[start : start + batch_size]},
                }],
            )

    # 3. 按关系类型分批（每批 500 条）恢复边
    if rels:
        by_rel_type = {}
        for r in rels:
            rtype = r.get("type", "REL")
            if not SAFE_CYPHER_IDENT.match(rtype):
                rtype = "REL"
            by_rel_type.setdefault(rtype, []).append({
                "startId": r["startId"],
                "endId": r["endId"],
                "props": r.get("props") or {},
            })
        for rtype, rows in by_rel_type.items():
            for start in range(0, len(rows), batch_size):
                neo4j_commit(
                    neo4j_url,
                    user,
                    password,
                    [{
                        "statement": (
                            "UNWIND $rows AS row "
                            "MATCH (a {__sync_id: row.startId}), (b {__sync_id: row.endId}) "
                            f"CREATE (a)-[r:{rtype}]->(b) SET r = row.props"
                        ),
                        "parameters": {"rows": rows[start : start + batch_size]},
                    }],
                )

    # 4. 清理临时关联字段 __sync_id
    neo4j_commit(neo4j_url, user, password, [{"statement": "MATCH (n) REMOVE n.__sync_id"}])
    print(f"Neo4j 覆写导入完成：共 {len(nodes)} 个节点、{len(rels)} 条关系。")


def main():
    parser = argparse.ArgumentParser(description="LexGuard AI ES & Neo4j Logical Data Sync Tool")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_es_exp = sub.add_parser("export-es")
    p_es_exp.add_argument("--es-url", default="http://127.0.0.1:9200")
    p_es_exp.add_argument("--prefix", default="lg_")
    p_es_exp.add_argument("--out", required=True)

    p_es_imp = sub.add_parser("import-es")
    p_es_imp.add_argument("--es-url", default="http://127.0.0.1:9200")
    p_es_imp.add_argument("--prefix", default="lg_")
    p_es_imp.add_argument("--in", dest="in_path", required=True)

    p_n4j_exp = sub.add_parser("export-neo4j")
    p_n4j_exp.add_argument("--neo4j-url", default="http://127.0.0.1:7474")
    p_n4j_exp.add_argument("--user", default="neo4j")
    p_n4j_exp.add_argument("--password", default="lexguard1234")
    p_n4j_exp.add_argument("--out", required=True)

    p_n4j_imp = sub.add_parser("import-neo4j")
    p_n4j_imp.add_argument("--neo4j-url", default="http://127.0.0.1:7474")
    p_n4j_imp.add_argument("--user", default="neo4j")
    p_n4j_imp.add_argument("--password", default="lexguard1234")
    p_n4j_imp.add_argument("--in", dest="in_path", required=True)

    args = parser.parse_args()
    if args.cmd == "export-es":
        export_es(args.es_url, args.prefix, args.out)
    elif args.cmd == "import-es":
        import_es(args.es_url, args.in_path, args.prefix)
    elif args.cmd == "export-neo4j":
        export_neo4j(args.neo4j_url, args.user, args.password, args.out)
    elif args.cmd == "import-neo4j":
        import_neo4j(args.neo4j_url, args.user, args.password, args.in_path)


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        sys.exit(1)
