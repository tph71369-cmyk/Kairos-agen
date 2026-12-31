#!/usr/bin/env python3
"""
Kairos Teach/Replay Action Router Trainer (Colab & Local Python 3.9+)

Trains the lightweight quantized INT8 action router expected by:
  app/src/main/java/com/kairos/agent/teach/TeachActionModelRunner.kt

Outputs exact model path:
  app/src/main/assets/models/kairos_teach_router.json

Optional (when --export-tflite is passed and TensorFlow is installed in Colab):
  app/src/main/assets/models/kairos_teach_router.tflite

Usage (local or Google Colab):
  python3 training/train_kairos_teach_router.py \
      --input kairos_traces.jsonl \
      --output app/src/main/assets/models/kairos_teach_router.json

To verify pipeline or bootstrap a starter model without an exported JSONL:
  python3 training/train_kairos_teach_router.py \
      --seed-if-empty \
      --output app/src/main/assets/models/kairos_teach_router.json
"""

from __future__ import annotations

import argparse
import base64
import json
import math
import os
import random
import re
import struct
from collections import Counter
from pathlib import Path
from typing import Dict, List, Tuple

MODEL_FORMAT_VERSION = "kairos_teach_router_int8_v1"
DEFAULT_NUM_FEATURES = 2048

CANONICAL_LABELS = [
    "tap",
    "input_text",
    "scroll",
    "back",
    "wait",
    "open_app",
    "dismiss_dialog",
    "copy_text",
    "paste_into",
]
LABEL_TO_IDX = {label: i for i, label in enumerate(CANONICAL_LABELS)}

BLOCKED_PACKAGES = {
    "com.miui.securitycenter",
    "com.miui.cleanmaster",
    "com.miui.guardprovider",
    "com.xiaomi.mipicks",
    "com.miui.msa.global",
    "com.miui.analytics",
}

DRIFT_PACKAGES = {
    "com.google.android.googlequicksearchbox",
    "com.google.android.searchbox",
    "org.telegram.messenger",
    "org.telegram.plus",
    "org.thunderdog.challegram",
    "com.android.vending",
}

WORD_SPLITTER = re.compile(r"[^a-z0-9_]+")


def fnv1a_32(text: str) -> int:
    """Bit-exact FNV-1a 32-bit hash matching TeachActionModelRunner.fnv1a32()."""
    h = 0x811C9DC5
    for b in text.encode("utf-8"):
        h ^= b
        h = (h * 0x01000193) & 0xFFFFFFFF
    return h & 0x7FFFFFFF


def extract_hashed_features(sample: dict, num_features: int = DEFAULT_NUM_FEATURES) -> Dict[int, float]:
    """Bit-exact feature extractor matching TeachActionModelRunner.extractHashedFeatures()."""
    counts: Dict[int, float] = {}

    def add_token(token: str, weight: float = 1.0) -> None:
        clean = token.strip().lower()
        if not clean:
            return
        idx = fnv1a_32(clean) % num_features
        counts[idx] = counts.get(idx, 0.0) + weight

    pkg = (sample.get("package_name") or "").strip()
    act_hint = (sample.get("action_hint") or "").strip()
    res_id = (sample.get("resource_id") or "").strip()
    goal = (sample.get("goal") or "").strip()
    target_text = (sample.get("target_text") or "").strip()
    content_desc = (sample.get("content_desc") or "").strip()
    tree_excerpt = (sample.get("tree_excerpt") or "").strip()

    if pkg:
        add_token(f"pkg:{pkg}", 2.0)
    if act_hint:
        add_token(f"act:{act_hint}", 2.2)
    if res_id:
        tail = res_id.rsplit("/", 1)[-1]
        add_token(f"res:{tail}", 2.0)

    def add_words(prefix: str, text: str, weight: float) -> None:
        if not text:
            return
        words = [w for w in WORD_SPLITTER.split(text.lower()) if len(w) >= 2][:24]
        for w in words:
            add_token(f"{prefix}:{w}", weight)

    add_words("g", goal, 1.5)
    add_words("t", target_text, 1.8)
    add_words("d", content_desc, 1.6)
    if tree_excerpt:
        add_words("s", tree_excerpt, 0.7)

    compact = f"{target_text} {content_desc}".strip().lower()
    if len(compact) >= 3:
        capped = compact[:48]
        for i in range(len(capped) - 2):
            gram = capped[i : i + 3]
            if gram.strip():
                add_token(f"c3:{gram}", 0.35)

    norm_sq = sum(v * v for v in counts.values())
    if norm_sq <= 0.0:
        return {}
    inv_norm = 1.0 / math.sqrt(norm_sq)
    return {k: v * inv_norm for k, v in counts.items()}


def normalize_label(raw: str) -> str:
    val = (raw or "").strip().lower()
    mapping = {
        "tap": "tap",
        "click": "tap",
        "long_press": "tap",
        "type": "input_text",
        "input_text": "input_text",
        "input": "input_text",
        "scroll": "scroll",
        "swipe": "scroll",
        "back": "back",
        "press_back": "back",
        "wait": "wait",
        "wait_for": "wait",
        "open_app": "open_app",
        "launch": "open_app",
        "dismiss_dialog": "dismiss_dialog",
        "copy_text": "copy_text",
        "copy": "copy_text",
        "paste_into": "paste_into",
        "paste": "paste_into",
    }
    return mapping.get(val, "")


def load_jsonl_dataset(paths: List[str]) -> Tuple[List[dict], dict]:
    samples: List[dict] = []
    dropped = Counter()
    for p in paths:
        if not os.path.isfile(p):
            continue
        with open(p, "r", encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line:
                    continue
                try:
                    row = json.loads(line)
                except json.JSONDecodeError:
                    dropped["bad_json"] += 1
                    continue

                status = (row.get("status") or "PASSED").strip().lower()
                if status not in {"passed", "done", "ok", "success"}:
                    dropped["failed_status"] += 1
                    continue

                verify = (row.get("verify_state") or "VERIFIED").strip().upper()
                if verify == "FAILED":
                    dropped["verify_failed"] += 1
                    continue

                pkg = (row.get("package_name") or "").strip().lower()
                target_pkg = (row.get("target_package") or "").strip().lower()
                if pkg in BLOCKED_PACKAGES:
                    dropped["blocked_package"] += 1
                    continue
                if pkg in DRIFT_PACKAGES and target_pkg and pkg != target_pkg:
                    dropped["off_task_drift"] += 1
                    continue
                if target_pkg and target_pkg != "global" and pkg and pkg != target_pkg:
                    dropped["wrong_package"] += 1
                    continue

                label = normalize_label(row.get("action_type", ""))
                if not label:
                    dropped["unknown_label"] += 1
                    continue

                samples.append(
                    {
                        "goal": row.get("goal", ""),
                        "package_name": pkg,
                        "target_text": row.get("target_text", ""),
                        "content_desc": row.get("content_desc", ""),
                        "resource_id": row.get("resource_id", ""),
                        "tree_excerpt": row.get("tree_excerpt", ""),
                        "action_hint": row.get("action_hint", ""),
                        "label": label,
                    }
                )
    return samples, dict(dropped)


def build_seed_dataset() -> List[dict]:
    """Minimal clean starter examples covering all 9 canonical actions + blocking dialogs."""
    rows = [
        ("input_text", "search movie", "org.telegram.messenger", "Search", "Search messages", "id/search_src_text"),
        ("input_text", "type download query", "idm.internet.download.manager", "Enter link", "URL input", "id/url_input"),
        ("input_text", "enter filename", "com.android.chrome", "Search or type web address", "Address bar", "id/url_bar"),
        ("input_text", "send message", "com.whatsapp", "Message", "Type a message", "id/entry"),
        ("input_text", "input text", "com.example.app", "", "EditText", "id/edit_text"),
        ("tap", "open download button", "idm.internet.download.manager", "Download", "Start download", "id/btn_download"),
        ("tap", "click start", "idm.internet.download.manager", "Start", "Confirm", "id/btn_start"),
        ("tap", "select first result", "org.telegram.messenger", "Spiderman 1080p", "Message item", "id/chat_row"),
        ("tap", "tap send", "com.whatsapp", "Send", "Send message", "id/send"),
        ("tap", "click menu", "com.example.app", "More", "More options", "id/menu_more"),
        ("scroll", "scroll down list", "org.telegram.messenger", "", "List", "id/recycler_view"),
        ("scroll", "swipe down results", "com.android.chrome", "Results", "Scroll view", "id/scroll_container"),
        ("scroll", "scroll up feed", "com.example.app", "", "Scroll down", "id/feed_list"),
        ("scroll", "scroll list", "idm.internet.download.manager", "Downloads", "RecyclerView", "id/list_downloads"),
        ("back", "press back", "org.telegram.messenger", "Back", "Navigate up", "id/back_btn"),
        ("back", "go back to search", "idm.internet.download.manager", "", "Back", "id/toolbar_back"),
        ("back", "back button", "com.whatsapp", "Back", "Close screen", "id/nav_back"),
        ("wait", "wait for download link", "org.telegram.messenger", "Loading", "Progress", "id/progress_bar"),
        ("wait", "wait for screen", "idm.internet.download.manager", "Preparing", "Spinner", "id/loading_spinner"),
        ("wait", "wait until ready", "com.android.chrome", "Please wait", "Loading bar", "id/progress"),
        ("open_app", "open 1dm", "idm.internet.download.manager", "1DM", "Launch app", ""),
        ("open_app", "launch whatsapp", "com.whatsapp", "WhatsApp", "Open app", ""),
        ("open_app", "open chrome", "com.android.chrome", "Chrome", "Open browser", ""),
        ("dismiss_dialog", "dismiss popup", "org.telegram.messenger", "Not now", "Update contacts?", "id/dialog_cancel"),
        ("dismiss_dialog", "skip sync prompt", "org.telegram.messenger", "Cancel", "Sync contacts dialog", "id/btn_negative"),
        ("dismiss_dialog", "close notification prompt", "com.example.app", "Skip", "Turn on notifications", "id/btn_skip"),
        ("copy_text", "copy download link", "org.telegram.messenger", "Copy", "Copy link", "id/action_copy"),
        ("copy_text", "copy url", "com.android.chrome", "Copy link", "Copy address", "id/copy_url"),
        ("copy_text", "copy text", "com.whatsapp", "Copy", "Copy message", "id/menu_copy"),
        ("paste_into", "paste link into 1dm", "idm.internet.download.manager", "Paste", "Paste URL", "id/btn_paste"),
        ("paste_into", "paste url into field", "com.android.chrome", "Paste", "Paste clipboard", "id/url_bar"),
        ("paste_into", "paste copied text", "com.example.app", "Paste", "Paste here", "id/paste_action"),
    ]
    out = []
    for label, goal, pkg, text, desc, res_id in rows:
        out.append(
            {
                "goal": goal,
                "package_name": pkg,
                "target_text": text,
                "content_desc": desc,
                "resource_id": res_id,
                "tree_excerpt": f"pkg={pkg} {text} {desc}",
                "action_hint": label,
                "label": label,
            }
        )
        # Also include an un-hinted copy so the model generalizes from text/resourceId alone.
        out.append(
            {
                "goal": goal,
                "package_name": pkg,
                "target_text": text,
                "content_desc": desc,
                "resource_id": res_id,
                "tree_excerpt": f"pkg={pkg} {text} {desc}",
                "action_hint": "",
                "label": label,
            }
        )
    return out


def softmax(logits: List[float]) -> List[float]:
    m = max(logits)
    exps = [math.exp(x - m) for x in logits]
    s = sum(exps) or 1.0
    return [e / s for e in exps]


def train_softmax_classifier(
    samples: List[dict],
    num_features: int = DEFAULT_NUM_FEATURES,
    epochs: int = 35,
    lr: float = 0.8,
    l2_reg: float = 1e-4,
    seed: int = 42,
) -> Tuple[List[List[float]], List[float], dict]:
    rng = random.Random(seed)
    num_classes = len(CANONICAL_LABELS)
    encoded = [(extract_hashed_features(s, num_features), LABEL_TO_IDX[s["label"]]) for s in samples]
    rng.shuffle(encoded)

    # Hold out 15% only when dataset is large enough to evaluate meaningfully.
    if len(encoded) >= 40:
        split = max(1, int(len(encoded) * 0.85))
        train_data, val_data = encoded[:split], encoded[split:]
    else:
        train_data, val_data = encoded, encoded

    weights = [[0.0] * num_features for _ in range(num_classes)]
    biases = [0.0] * num_classes

    # Mild class-balance weights so rare classes like dismiss_dialog / copy_text stay sharp.
    counts = Counter(y for _, y in train_data)
    mean_count = sum(counts.values()) / max(1, len(counts))
    class_weight = [
        min(3.0, max(0.5, mean_count / max(1, counts.get(c, 1)))) for c in range(num_classes)
    ]

    for epoch in range(epochs):
        rng.shuffle(train_data)
        progress = epoch / max(1, epochs - 1)
        cur_lr = lr * (0.1 + 0.9 * 0.5 * (1.0 + math.cos(math.pi * progress)))
        for feats, target in train_data:
            logits = [biases[c] for c in range(num_classes)]
            for idx, val in feats.items():
                for c in range(num_classes):
                    logits[c] += weights[c][idx] * val
            probs = softmax(logits)
            cw = class_weight[target]
            for c in range(num_classes):
                grad = (probs[c] - (1.0 if c == target else 0.0)) * cw
                biases[c] -= cur_lr * grad
                row = weights[c]
                for idx, val in feats.items():
                    row[idx] -= cur_lr * (grad * val + l2_reg * row[idx])

    def evaluate(ds: List[Tuple[Dict[int, float], int]]) -> float:
        if not ds:
            return 0.0
        correct = 0
        for feats, target in ds:
            logits = [biases[c] for c in range(num_classes)]
            for idx, val in feats.items():
                for c in range(num_classes):
                    logits[c] += weights[c][idx] * val
            pred = max(range(num_classes), key=lambda c: logits[c])
            if pred == target:
                correct += 1
        return correct / len(ds)

    metrics = {
        "train_size": len(train_data),
        "val_size": len(val_data),
        "train_acc": round(evaluate(train_data), 4),
        "val_acc": round(evaluate(val_data), 4),
        "class_counts": {CANONICAL_LABELS[c]: counts.get(c, 0) for c in range(num_classes)},
    }
    return weights, biases, metrics


def quantize_and_export_json(
    weights: List[List[float]],
    biases: List[float],
    num_features: int,
    output_path: str,
    version: str,
    metrics: dict,
) -> int:
    max_abs = max((abs(w) for row in weights for w in row), default=0.0)
    scale = (max_abs / 127.0) if max_abs > 1e-9 else 1e-4
    q_bytes = bytearray()
    for row in weights:
        for w in row:
            q = int(round(w / scale))
            q = max(-127, min(127, q))
            q_bytes.append(struct.pack("b", q)[0])

    payload = {
        "format": MODEL_FORMAT_VERSION,
        "version": version,
        "num_features": num_features,
        "labels": CANONICAL_LABELS,
        "weight_scale": round(scale, 8),
        "weight_zero_point": 0,
        "weights_int8_b64": base64.b64encode(bytes(q_bytes)).decode("ascii"),
        "biases": [round(b, 6) for b in biases],
        "metrics": metrics,
    }
    out = Path(output_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(payload, separators=(",", ":")), encoding="utf-8")
    return out.stat().st_size


def maybe_export_tflite(weights: List[List[float]], biases: List[float], num_features: int, tflite_path: str) -> bool:
    try:
        import numpy as np  # type: ignore
        import tensorflow as tf  # type: ignore
    except ImportError:
        print("[INFO] TensorFlow/NumPy not installed; skipping optional .tflite export.")
        return False

    w_np = np.array(weights, dtype=np.float32).T  # [num_features, num_classes]
    b_np = np.array(biases, dtype=np.float32)

    model = tf.keras.Sequential(
        [
            tf.keras.layers.Input(shape=(num_features,), dtype=tf.float32),
            tf.keras.layers.Dense(len(CANONICAL_LABELS), activation="softmax"),
        ]
    )
    model.layers[0].set_weights([w_np, b_np])
    converter = tf.lite.TFLiteConverter.from_keras_model(model)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    tflite_bytes = converter.convert()
    out = Path(tflite_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_bytes(tflite_bytes)
    print(f"[OK] Exported optional TFLite model: {out} ({len(tflite_bytes)} bytes)")
    return True


def main() -> None:
    parser = argparse.ArgumentParser(description="Train Kairos quantized Teach/Replay action router.")
    parser.add_argument("--input", nargs="*", default=[], help="One or more exported kairos_traces_*.jsonl files")
    parser.add_argument(
        "--output",
        default="app/src/main/assets/models/kairos_teach_router.json",
        help="Exact JSON asset path loaded by TeachActionModelRunner",
    )
    parser.add_argument("--tflite-output", default="app/src/main/assets/models/kairos_teach_router.tflite")
    parser.add_argument("--export-tflite", action="store_true", help="Also emit quantized .tflite (requires TensorFlow)")
    parser.add_argument("--num-features", type=int, default=DEFAULT_NUM_FEATURES)
    parser.add_argument("--epochs", type=int, default=35)
    parser.add_argument("--lr", type=float, default=0.8)
    parser.add_argument("--version", default="1.0.0")
    parser.add_argument("--seed-if-empty", action="store_true", help="Bootstrap with clean starter examples if JSONL is empty")
    args = parser.parse_args()

    samples, dropped = load_jsonl_dataset(args.input)
    print(f"[DATA] Loaded {len(samples)} clean in-app step(s); dropped={dropped}")
    if not samples:
        if args.seed_if_empty:
            samples = build_seed_dataset()
            print(f"[DATA] Bootstrapped {len(samples)} clean seed examples.")
        else:
            raise SystemExit("No clean samples found. Pass a filtered JSONL file via --input or add --seed-if-empty.")

    weights, biases, metrics = train_softmax_classifier(
        samples=samples,
        num_features=args.num_features,
        epochs=args.epochs,
        lr=args.lr,
    )
    size_bytes = quantize_and_export_json(
        weights=weights,
        biases=biases,
        num_features=args.num_features,
        output_path=args.output,
        version=args.version,
        metrics=metrics,
    )
    print(f"[OK] Exported quantized INT8 model: {args.output} ({size_bytes} bytes)")
    print(f"[METRICS] {json.dumps(metrics)}")

    if args.export_tflite:
        maybe_export_tflite(weights, biases, args.num_features, args.tflite_output)


if __name__ == "__main__":
    main()
