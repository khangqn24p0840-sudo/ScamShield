#!/usr/bin/env python3
"""Validate supplemental v2 quality, semantic scenario splits and combined audit."""
from __future__ import annotations
import argparse,csv,json,re
from collections import Counter,defaultdict
from pathlib import Path
from typing import Any
from .audit import audit_conversation_risk_coupling
from .validate_supplemental import find_groups,read_jsonl

ROOT=Path(__file__).resolve().parents[2]
V2=Path("ml/phobert_multitask/supplemental_v2")
V1=Path("ml/phobert_multitask/supplemental_v1")
BASE=Path("vietnamese_scam_intent_dataset/cleaned/splits")
SPLITS=("train","val","test")
LABELS={"MULTI_TURN_ESCALATION","SINGLE_DIRECT_REQUEST","REPORT_ONLY","SAFETY_DISCUSSION","NORMAL_CONVERSATION","INSUFFICIENT_CONTEXT"}
RISKS={"SCAM_LIKELY","BENIGN","UNCERTAIN"}
INTENTS={"DIRECT_REQUEST","INDIRECT_REQUEST","REPORTING","SAFETY_ADVICE","QUESTION","NEUTRAL","FRAGMENT_CONTEXT"}
ACTIONS={"OTP","TRANSFER_MONEY","PASSWORD","IDENTITY","INSTALL_APP","CLICK_LINK","SHARE_SCREEN","NONE","OTHER"}
FLAGS={"contains_quote","trust_building","secrecy","pressure","blocks_verification"}
CELLS={
("MULTI_TURN_ESCALATION","SCAM_LIKELY"),("MULTI_TURN_ESCALATION","BENIGN"),("MULTI_TURN_ESCALATION","UNCERTAIN"),
("SINGLE_DIRECT_REQUEST","SCAM_LIKELY"),("SINGLE_DIRECT_REQUEST","BENIGN"),("SINGLE_DIRECT_REQUEST","UNCERTAIN"),
("REPORT_ONLY","BENIGN"),("REPORT_ONLY","UNCERTAIN"),
("SAFETY_DISCUSSION","SCAM_LIKELY"),("SAFETY_DISCUSSION","BENIGN"),("SAFETY_DISCUSSION","UNCERTAIN"),
("NORMAL_CONVERSATION","BENIGN"),("NORMAL_CONVERSATION","UNCERTAIN"),
("INSUFFICIENT_CONTEXT","SCAM_LIKELY"),("INSUFFICIENT_CONTEXT","BENIGN"),("INSUFFICIENT_CONTEXT","UNCERTAIN")
}

def validate_row(c:dict[str,Any])->None:
 cid=str(c.get("conversation_id",""))
 if not cid.startswith("SUPV2-") or c.get("source_type")!="synthetic_assistant_draft" or c.get("dataset_version")!="2.0" or c.get("guideline_version")!="1.0" or c.get("review_status")!="draft_requires_human_review":
  raise ValueError(f"{cid}: invalid ID/provenance/version")
 if c.get("conversation_label") not in LABELS or c.get("conversation_risk") not in RISKS or not str(c.get("annotation_rationale","")).strip():
  raise ValueError(f"{cid}: invalid labels/rationale")
 domain=str(c.get("scenario_domain_id",""))
 match=re.search(r"_(\d{2})$",str(c.get("scenario_id","")))
 if not match or domain!=f"DOMAIN_{int(match.group(1)):02d}" or int(match.group(1)) not in range(1,17):
  raise ValueError(f"{cid}: scenario domain mismatch")
 ms=c.get("messages")
 if not isinstance(ms,list) or not 1<=len(ms)<=16: raise ValueError(f"{cid}: message count invalid")
 prev=-1
 for i,m in enumerate(ms,1):
  if m.get("turn_id")!=i or m.get("speaker") not in {"USER","CONTACT"}: raise ValueError(f"{cid}/{i}: turn/speaker invalid")
  t=m.get("time_seconds")
  if not isinstance(t,(int,float)) or t<prev: raise ValueError(f"{cid}/{i}: timestamp invalid")
  prev=t
  if not str(m.get("text","")).strip() or m.get("intent") not in INTENTS or m.get("target_action") not in ACTIONS: raise ValueError(f"{cid}/{i}: text/intent/action invalid")
  if any(not isinstance(m.get(f),bool) for f in FLAGS): raise ValueError(f"{cid}/{i}: invalid flags")
  if m["contains_quote"]:
   text=m["text"].lower()
   marks=any(q in m["text"] for q in ("“","”",'"',"‘","’"))
   paraphrase="nội dung nói" in text or ("chuyển tiếp" in text and "đoạn này" in text)
   if not marks and not paraphrase: raise ValueError(f"{cid}/{i}: contains_quote=true without quote/attribution")
  elif any(q in m["text"] for q in ("“","”")): raise ValueError(f"{cid}/{i}: quote marks but contains_quote=false")

def read_manifest(path:Path)->dict[str,dict]:
 with path.open(encoding="utf-8-sig",newline="") as f:
  reader=csv.DictReader(f); required={"conversation_id","scenario_id","scenario_domain_id","template_group_id","conversation_label","conversation_risk","cleaned_split","source_type","annotation_rationale"}
  if not required.issubset(set(reader.fieldnames or [])): raise ValueError("manifest columns missing")
  rows=list(reader)
 out={}
 for r in rows:
  if not r["conversation_id"] or r["conversation_id"] in out: raise ValueError("duplicate manifest ID")
  out[r["conversation_id"]]=r
 return out

def review_focus(rows:list[dict])->dict:
 by=defaultdict(list)
 for c in rows: by[c["conversation_label"]].append(c)
 reports=by["REPORT_ONLY"]
 if len(reports)!=32: raise ValueError("expected 32 report-only rows")
 for c in reports:
  first=c["messages"][0]
  if first["intent"]!="REPORTING" or not first["contains_quote"]: raise ValueError(f"{c['conversation_id']}: report label/quote mismatch")
  text=" ".join(m["text"].lower() for m in c["messages"])
  if c["conversation_risk"]=="BENIGN" and not any(x in text for x in ("không làm theo","ko làm theo")): raise ValueError(f"{c['conversation_id']}: benign report does not say narrator refused")
 safety=by["SAFETY_DISCUSSION"]
 if len(safety)!=48: raise ValueError("expected 48 safety discussions")
 for c in safety:
  advice=[m for m in c["messages"] if m["intent"]=="SAFETY_ADVICE"]
  if not advice: raise ValueError(f"{c['conversation_id']}: no safety advice")
  if c["conversation_risk"]=="BENIGN":
   if any(m["contains_quote"] for m in advice) or not any("otp" in m["text"].lower() and re.search(r"(không|đừng|tuyệt đối không).{0,100}(otp|mã)|(otp|mã).{0,100}(không|đừng)",m["text"].lower()) for m in advice): raise ValueError(f"{c['conversation_id']}: benign advice flags/content mismatch")
  elif c["conversation_risk"]=="SCAM_LIKELY":
   if not any(m["target_action"]!="NONE" and m["pressure"] for m in advice) or not any(m["blocks_verification"] for m in c["messages"]): raise ValueError(f"{c['conversation_id']}: disguised advice lacks harmful request/verification block")
  elif not any(m["contains_quote"] for m in advice): raise ValueError(f"{c['conversation_id']}: forwarded advice lacks attribution")
 direct=[c for c in rows if c["conversation_label"]=="SINGLE_DIRECT_REQUEST" and c["conversation_risk"]=="BENIGN"]
 otp=[c for c in direct if any(m["target_action"]=="OTP" for m in c["messages"])]
 identity=[c for c in direct if any(m["target_action"]=="IDENTITY" for m in c["messages"])]
 otp_text=" ".join(m["text"].lower() for c in otp for m in c["messages"])
 id_text=" ".join(m["text"].lower() for c in identity for m in c["messages"])
 if "ứng dụng chính thức" not in otp_text or "không đọc hay gửi mã" not in otp_text: raise ValueError("missing benign user-initiated OTP counterexample")
 if "cổng học bổng chính thức" not in id_text or "không gửi qua tin nhắn riêng" not in id_text: raise ValueError("missing benign official-portal identity counterexample")
 if any(re.search(r"Hãy tự mở (?:giáo viên|quầy|số điện thoại|bảng thông báo|địa chỉ văn phòng)",m["text"],re.I) for c in rows for m in c["messages"]): raise ValueError("malformed generated safety wording remains")
 return {"report_only_rows_reviewed":len(reports),"safety_discussion_rows_reviewed":len(safety),
         "benign_sensitive_request_examples":{"otp":[c["conversation_id"] for c in otp],"identity_document":[c["conversation_id"] for c in identity]},
         "safety_quote_flag_false_positives":0,"malformed_safety_instructions":0}

def main()->int:
 p=argparse.ArgumentParser();p.add_argument("--repo-root",type=Path,default=ROOT);a=p.parse_args();root=a.repo_root.resolve();d=root/V2
 full=read_jsonl(d/"conversations.jsonl")
 if len(full)!=256: raise ValueError(f"expected 256 rows, got {len(full)}")
 ids=[c["conversation_id"] for c in full]
 if len(set(ids))!=256: raise ValueError("duplicate v2 IDs")
 for c in full: validate_row(c)
 cells=Counter((c["conversation_label"],c["conversation_risk"]) for c in full)
 if set(cells)!=CELLS or any(cells[k]!=16 for k in CELLS): raise ValueError(f"unexpected label-risk cells: {cells}")
 manifest=read_manifest(d/"template_groups.csv")
 if set(manifest)!=set(ids): raise ValueError("manifest/master IDs differ")
 domain_splits=defaultdict(set);domain_counts=Counter();group_domains=defaultdict(set)
 for c in full:
  cid=c["conversation_id"];m=manifest[cid];n=int(c["scenario_domain_id"].split("_")[1]);expected="train" if n<=8 else "val" if n<=12 else "test"
  if m["scenario_domain_id"]!=c["scenario_domain_id"] or m["template_group_id"]!=f"SUPV2DG{n:02d}" or m["cleaned_split"]!=expected:
   raise ValueError(f"{cid}: manifest domain/group/split mismatch")
  if m["conversation_label"]!=c["conversation_label"] or m["conversation_risk"]!=c["conversation_risk"] or m["source_type"]!=c["source_type"]: raise ValueError(f"{cid}: manifest metadata mismatch")
  domain_splits[c["scenario_domain_id"]].add(expected);domain_counts[c["scenario_domain_id"]]+=1;group_domains[m["template_group_id"]].add(c["scenario_domain_id"])
 if len(domain_splits)!=16 or any(len(v)!=1 for v in domain_splits.values()) or set(domain_counts.values())!={16}: raise ValueError("scenario domain groups cross splits or have wrong size")
 if len(group_domains)!=16 or any(len(v)!=1 for v in group_domains.values()): raise ValueError("expected 16 semantic scenario groups")
 domain_split_counts=Counter(next(iter(v)) for v in domain_splits.values())
 if domain_split_counts!=Counter({"train":8,"val":4,"test":4}): raise ValueError(f"unexpected domain split counts: {domain_split_counts}")
 split_rows={};seen=set();cell_split=Counter()
 for s in SPLITS:
  split_rows[s]=read_jsonl(d/"splits"/f"{s}.jsonl")
  for c in split_rows[s]:
   cid=c["conversation_id"]
   if cid in seen or cid not in manifest or manifest[cid]["cleaned_split"]!=s: raise ValueError(f"{cid}: split duplication or manifest mismatch")
   seen.add(cid)
   if c!=next(x for x in full if x["conversation_id"]==cid): raise ValueError(f"{cid}: split copy differs from master")
   cell_split[(c["conversation_label"],c["conversation_risk"],s)]+=1
 if seen!=set(ids): raise ValueError("splits do not cover master exactly once")
 for label,risk in CELLS:
  for s,n in {"train":8,"val":4,"test":4}.items():
   if cell_split[(label,risk,s)]!=n: raise ValueError(f"{label}|{risk}|{s}: expected {n}, got {cell_split[(label,risk,s)]}")
 lexical=find_groups(full)
 for group in lexical:
  member_splits={manifest[cid]["cleaned_split"] for cid in group}
  if len(member_splits)>1: raise ValueError("a lexical near-duplicate group crosses v2 splits: "+", ".join(sorted(group)))
 base={s:read_jsonl(root/BASE/f"{s}.jsonl") for s in SPLITS}
 v1d=root/V1;v1=read_jsonl(v1d/"conversations.jsonl")
 if len(v1)!=64: raise ValueError(f"expected 64 v1 rows, got {len(v1)}")
 v1splits={s:read_jsonl(v1d/"splits"/f"{s}.jsonl") for s in SPLITS}
 basecount=sum(len(v) for v in base.values())
 allids=[c["conversation_id"] for s in SPLITS for c in base[s]]+[c["conversation_id"] for c in v1]+ids
 if basecount!=795 or len(set(allids))!=len(allids): raise ValueError("base count or cross-dataset ID uniqueness failed")
 combined_rows=[c for s in SPLITS for c in base[s]]+v1+full
 groups=find_groups(combined_rows)
 for g in groups:
  if any(cid.startswith("SUPV2-") for cid in g) and len(g)>1: raise ValueError("v2 near-duplicate against base/v1: "+", ".join(sorted(g)))
 split_by_id={}
 for s in SPLITS:
  for c in base[s]+v1splits[s]+split_rows[s]:split_by_id[c["conversation_id"]]=s
 for g in groups:
  if len({split_by_id[cid] for cid in g if cid in split_by_id})>1: raise ValueError("lexical near-duplicate group crosses splits")
 focus=review_focus(full)
 v2audit=audit_conversation_risk_coupling(split_rows)
 combined={s:base[s]+v1splits[s]+split_rows[s] for s in SPLITS}
 combinedaudit=audit_conversation_risk_coupling(combined)
 stats={}
 for s,items in split_rows.items():
  stats[s]={"conversations":len(items),"messages":sum(len(c["messages"]) for c in items),
   "scenario_domains":len({c["scenario_domain_id"] for c in items}),
   "conversation_labels":dict(sorted(Counter(c["conversation_label"] for c in items).items())),
   "conversation_risks":dict(sorted(Counter(c["conversation_risk"] for c in items).items()))}
 limitations=["All v2 examples are synthetic assistant-authored drafts, not verified user conversations.",
  "Label-only audit is a lookup baseline, not PhoBERT model quality.",
  "Synthetic validation does not establish real-world generalisation.",
  "The 16 scenario domains are designed examples, not a representative sample of real conversations.",
  "Human approval is required before treating v2 as gold labels.",
  "The trainer still consumes only the original cleaned base splits; v1 and v2 are not merged."]
 report={"title":"ScamShield supplemental synthetic dataset v2 quality validation","status":"PASS",
  "source_type":"synthetic_assistant_draft","guideline_version":"1.0","conversations":len(full),
  "messages":sum(len(c["messages"]) for c in full),"lexical_near_duplicate_groups":len(lexical),
  "scenario_domain_groups":len(domain_splits),"cross_split_scenario_domain_leakage":0,
  "near_duplicate_v2_rows_against_base_and_v1":0,
  "label_risk_cell_counts":{f"{l}|{r}":cells[(l,r)] for l,r in sorted(CELLS)},
  "split_stats":stats,"review_focus":focus,"supplemental_v2_only_audit":v2audit,
  "combined_base_v1_v2_audit":combinedaudit,
  "base_v1_v2_counts":{"base":basecount,"supplemental_v1":len(v1),"supplemental_v2":len(full),"combined":basecount+len(v1)+len(full)},
  "limitations":limitations}
 (d/"audit_report.json").write_text(json.dumps(v2audit,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
 (d/"combined_audit_report.json").write_text(json.dumps(combinedaudit,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
 (d/"validation_report.json").write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
 (d/"dataset_report.json").write_text(json.dumps({"title":"ScamShield supplemental synthetic dataset v2","dataset_version":"2.0",
  "guideline_version":"1.0","source_type":"synthetic_assistant_draft","review_status":"draft_requires_human_review",
  "conversation_count":len(full),"message_count":report["messages"],"lexical_near_duplicate_groups":len(lexical),
  "scenario_domain_groups":len(domain_splits),"label_risk_counts":report["label_risk_cell_counts"],
  "split_stats":stats,"review_focus":focus,"combined_base_v1_v2_lookup_baseline":combinedaudit["majority_by_label_baseline"],
  "limitations":limitations},ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
 print(json.dumps(report,ensure_ascii=False,indent=2));print("Supplemental v2 quality validation: PASS");return 0
if __name__=="__main__":raise SystemExit(main())
