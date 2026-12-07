#!/usr/bin/env python3
"""Validate supplemental synthetic conversations and audit them with the base corpus."""
from __future__ import annotations
import argparse, csv, json, re, unicodedata
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any
from .audit import audit_conversation_risk_coupling

LABELS={"MULTI_TURN_ESCALATION","SINGLE_DIRECT_REQUEST","REPORT_ONLY","SAFETY_DISCUSSION","NORMAL_CONVERSATION","INSUFFICIENT_CONTEXT"}
RISKS={"SCAM_LIKELY","BENIGN","UNCERTAIN"}
INTENTS={"DIRECT_REQUEST","INDIRECT_REQUEST","REPORTING","SAFETY_ADVICE","QUESTION","NEUTRAL","FRAGMENT_CONTEXT"}
ACTIONS={"OTP","TRANSFER_MONEY","PASSWORD","IDENTITY","INSTALL_APP","CLICK_LINK","SHARE_SCREEN","NONE","OTHER"}
FLAGS={"contains_quote","trust_building","secrecy","pressure","blocks_verification"}
SPLITS=("train","val","test")
SUP=Path("ml/phobert_multitask/supplemental_v1")
BASE=Path("vietnamese_scam_intent_dataset/cleaned/splits")

def read_jsonl(path:Path)->list[dict[str,Any]]:
    if not path.is_file(): raise FileNotFoundError(path)
    out=[]
    with path.open(encoding="utf-8") as f:
        for n,line in enumerate(f,1):
            if not line.strip(): continue
            try: row=json.loads(line)
            except json.JSONDecodeError as e: raise ValueError(f"{path}:{n}: {e}") from e
            if not isinstance(row,dict): raise ValueError(f"{path}:{n}: expected object")
            out.append(row)
    return out

def tokens(text:str)->list[str]:
    v=unicodedata.normalize("NFD",str(text).casefold())
    v="".join(c for c in v if unicodedata.category(c)!="Mn").replace("đ","d")
    v=re.sub(r"https?://\S+|www\.\S+"," urltoken ",v)
    v=re.sub(r"\b[\w.-]+\.(?:com|vn|net|org|top|xyz|cc|click|info|app)\b"," urltoken ",v)
    v=re.sub(r"\d+(?:[.,]\d+)?"," numtoken ",v)
    return re.findall(r"[a-z0-9]+",v)

def shingle_set(conv:dict)->set[str]:
    out=set()
    for m in conv["messages"]:
        t=tokens(m["text"])
        out.update(" ".join(t[i:i+3]) for i in range(len(t)-2))
    return out

def find_groups(rows:list[dict])->set[frozenset[str]]:
    shingles=[shingle_set(c) for c in rows]
    parent=list(range(len(rows)))
    def root(i):
        while parent[i]!=i:
            parent[i]=parent[parent[i]]; i=parent[i]
        return i
    for i,a in enumerate(shingles):
        for j in range(i+1,len(rows)):
            b=shingles[j]; shared=len(a&b)
            if shared<5: continue
            union=len(a)+len(b)-shared
            if not union or shared/union<0.90: continue
            x,y=rows[i],rows[j]
            if (x["conversation_label"],x["conversation_risk"])!=(y["conversation_label"],y["conversation_risk"]):
                raise ValueError(f"Near-duplicate label/risk conflict: {x['conversation_id']} / {y['conversation_id']}")
            ra,rb=root(i),root(j)
            if ra!=rb: parent[rb]=ra
    groups=defaultdict(set)
    for i,row in enumerate(rows): groups[root(i)].add(row["conversation_id"])
    return {frozenset(v) for v in groups.values()}

def validate_row(c:dict)->None:
    cid=str(c.get("conversation_id",""))
    if not cid.startswith("SUPV1-"): raise ValueError(f"{cid}: invalid supplemental ID")
    if c.get("source_type")!="synthetic_assistant_draft" or c.get("guideline_version")!="1.0":
        raise ValueError(f"{cid}: provenance/guideline metadata missing")
    if c.get("conversation_label") not in LABELS or c.get("conversation_risk") not in RISKS:
        raise ValueError(f"{cid}: invalid conversation labels")
    if not c.get("annotation_rationale","").strip(): raise ValueError(f"{cid}: rationale missing")
    ms=c.get("messages")
    if not isinstance(ms,list) or not 1<=len(ms)<=16: raise ValueError(f"{cid}: message count out of bounds")
    previous=-1
    for i,m in enumerate(ms,1):
        if m.get("turn_id")!=i or m.get("speaker") not in {"USER","CONTACT"}: raise ValueError(f"{cid}/{i}: turn/speaker invalid")
        t=m.get("time_seconds")
        if not isinstance(t,(int,float)) or t<previous: raise ValueError(f"{cid}/{i}: timestamp invalid")
        previous=t
        if not str(m.get("text","")).strip() or m.get("intent") not in INTENTS or m.get("target_action") not in ACTIONS:
            raise ValueError(f"{cid}/{i}: text/intent/action invalid")
        for flag in FLAGS:
            if not isinstance(m.get(flag),bool): raise ValueError(f"{cid}/{i}: {flag} must be boolean")

def read_manifest(path:Path)->dict[str,dict]:
    with path.open(encoding="utf-8-sig",newline="") as f:
        r=csv.DictReader(f)
        needed={"conversation_id","template_group_id","conversation_label","conversation_risk","cleaned_split","source_type"}
        if not needed.issubset(set(r.fieldnames or [])): raise ValueError("Manifest columns missing")
        rows=list(r)
    out={}
    for row in rows:
        if row["conversation_id"] in out: raise ValueError("Duplicate manifest ID")
        out[row["conversation_id"]]=row
    return out

def main()->int:
    p=argparse.ArgumentParser()
    p.add_argument("--repo-root",type=Path,default=Path(__file__).resolve().parents[2])
    a=p.parse_args(); root=a.repo_root.resolve(); d=root/SUP
    full=read_jsonl(d/"conversations.jsonl")
    if len(full)!=64: raise ValueError(f"Expected 64 conversations, got {len(full)}")
    ids=[c.get("conversation_id") for c in full]
    if len(set(ids))!=len(ids): raise ValueError("Duplicate/missing conversation IDs")
    for c in full: validate_row(c)
    manifest=read_manifest(d/"template_groups.csv")
    if set(manifest)!=set(ids): raise ValueError("Manifest and master JSONL IDs differ")

    splits={}
    seen={}
    for split in SPLITS:
        rows=read_jsonl(d/"splits"/f"{split}.jsonl"); splits[split]=rows
        for c in rows:
            cid=c["conversation_id"]
            if cid in seen: raise ValueError(f"{cid} appears in multiple splits")
            seen[cid]=split
            if cid not in manifest or manifest[cid]["cleaned_split"]!=split: raise ValueError(f"{cid}: manifest split mismatch")
            if c!=next(x for x in full if x["conversation_id"]==cid): raise ValueError(f"{cid}: split differs from master")
    if set(seen)!=set(ids): raise ValueError("Splits do not cover master JSONL exactly once")

    computed=find_groups(full)
    by_group=defaultdict(set)
    for cid,row in manifest.items(): by_group[row["template_group_id"]].add(cid)
    declared={frozenset(v) for v in by_group.values()}
    if computed!=declared: raise ValueError("Manifest template groups differ from near-duplicate audit")
    split_by_group=defaultdict(set)
    for cid,row in manifest.items(): split_by_group[row["template_group_id"]].add(row["cleaned_split"])
    if any(len(s)!=1 for s in split_by_group.values()): raise ValueError("Template group crosses splits")

    cells=Counter((c["conversation_label"],c["conversation_risk"]) for c in full)
    if len(cells)!=16 or any(v!=4 for v in cells.values()): raise ValueError(f"Unexpected label-risk distribution: {cells}")
    for label in LABELS:
        if len({risk for lab,risk in cells if lab==label})<2: raise ValueError(f"{label} needs multiple risks")

    base={s:read_jsonl(root/BASE/f"{s}.jsonl") for s in SPLITS}
    base_ids={c["conversation_id"] for rows in base.values() for c in rows}
    if base_ids & set(ids): raise ValueError("Supplemental IDs overlap the base corpus")
    sup_audit=audit_conversation_risk_coupling(splits)
    combined={s:base[s]+splits[s] for s in SPLITS}
    combined_audit=audit_conversation_risk_coupling(combined)

    stats={}
    for s in SPLITS:
        rows=splits[s]
        stats[s]={
          "conversations":len(rows),"messages":sum(len(c["messages"]) for c in rows),
          "template_groups":len({manifest[c["conversation_id"]]["template_group_id"] for c in rows}),
          "conversation_labels":dict(sorted(Counter(c["conversation_label"] for c in rows).items())),
          "conversation_risks":dict(sorted(Counter(c["conversation_risk"] for c in rows).items()))
        }
    report={
      "title":"ScamShield supplemental synthetic dataset v1 validation","status":"PASS",
      "source_type":"synthetic_assistant_draft","conversations":len(full),
      "messages":sum(len(c["messages"]) for c in full),"template_groups":len(computed),
      "cross_split_template_group_leakage":0,
      "label_risk_cell_counts":{f"{l}|{r}":n for (l,r),n in sorted(cells.items())},
      "split_stats":stats,"supplemental_only_audit":sup_audit,
      "combined_base_plus_supplemental_audit":combined_audit,
      "base_corpus_conversations":len(base_ids),"combined_conversations":len(base_ids)+len(ids),
      "limitations":[
        "All v1 examples are synthetic assistant-authored drafts, not verified user conversations.",
        "A non-perfect lookup audit does not prove absence of other leakage or shortcut learning.",
        "The combined corpus remains dominated by the original 795 generated conversations.",
        "This validator does not train PhoBERT or alter the epoch-5 checkpoint."
      ]
    }
    (d/"audit_report.json").write_text(json.dumps(sup_audit,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    (d/"combined_audit_report.json").write_text(json.dumps(combined_audit,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    (d/"validation_report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print("Supplemental dataset validation: PASS")
    print(json.dumps(report,ensure_ascii=False,indent=2))
    return 0

if __name__=="__main__":
    raise SystemExit(main())
