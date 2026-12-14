#!/usr/bin/env python3
"""
Build Adwen book packs (.adwenbook) on a laptop, once, for every textbook.

A pack holds the book's text split into passages plus the AI-search vectors, so
tablets don't spend minutes preparing each book. Copy the packs to the tablets
(USB, Bluetooth, shared folder, MDM) and add them in Adwen's Library tab.

Setup (once):
    pip install llama-cpp-python pypdf numpy
    download bge-small-en-v1.5-q8_0.gguf (the same search model the app uses):
    https://huggingface.co/ggml-org/bge-small-en-v1.5-Q8_0-GGUF

Use:
    python adwen_book_pack.py --model bge-small-en-v1.5-q8_0.gguf book1.pdf book2.pdf ...
    python adwen_book_pack.py --model bge-small-en-v1.5-q8_0.gguf --out packs/ textbooks/*.pdf
    python adwen_book_pack.py --keywords-only notes.txt        (no AI search, just the text)

The splitting rules match the app (rag/Library.kt: Chunker), so search behaves the same.
"""
import argparse, json, os, re, struct, sys, time, zipfile

EMBEDDER_ID = "bge-small-en-v1.5"   # must match EmbedderSpec.BGE_SMALL.id in the app
DOC_PREFIX = ""                      # BGE: no prefix for passages (queries get one, in the app)


# ---------- reading ----------

def read_pdf(path):
    from pypdf import PdfReader
    r = PdfReader(path)
    pages = []
    for i, p in enumerate(r.pages):
        t = p.extract_text() or ""
        if t.strip():
            pages.append((i + 1, t))
    title = (r.metadata.title if r.metadata and r.metadata.title else None)
    return title, pages


MARKER = re.compile(r"^\s*(?:=+\s*)?\[?\s*page\s+(\d+)\s*\]?(?:\s*=+)?\s*$", re.I)

def read_text(path):
    text = open(path, encoding="utf-8", errors="replace").read()
    pages, page, buf, saw = [], 1, [], False
    for line in text.split("\n"):
        m = MARKER.match(line)
        if m:
            if "".join(buf).strip(): pages.append((page, "\n".join(buf)))
            buf, page, saw = [], int(m.group(1)), True
        else:
            buf.append(line)
    if "".join(buf).strip(): pages.append((page, "\n".join(buf)))
    if not saw and len(pages) == 1:   # no markers: ~400 words per "page"
        parts = re.split(r"(?<=\n\n)", pages[0][1])
        out, cur, n, p = [], [], 0, 1
        for w in parts:
            cur.append(w); n += len(w.split(" "))
            if n > 400: out.append((p, "".join(cur))); p += 1; cur, n = [], 0
        if "".join(cur).strip(): out.append((p, "".join(cur)))
        pages = out
    return None, pages


# ---------- splitting (same rules as the app) ----------

def clean_pdf_text(t):
    t = t.replace("\r", "")
    t = re.sub(r"-\n(?=[a-z])", "", t)
    t = "\n".join(l for l in t.split("\n") if not re.fullmatch(r"\d{1,4}", l.strip()))
    return re.sub(r"(?<![.!?:\n])\n(?!\n)(?=[a-z(])", " ", t)

def looks_like_heading(p):
    if len(p) > 80 or len(p) < 3: return False
    if p.endswith((".", ",", ";")): return False
    words = p.split(" ")
    if len(words) > 10: return False
    caps = sum(1 for w in words if w[:1].isupper() or w[:1].isdigit())
    return caps >= (len(words) + 1) // 2

def sentences(p):
    return [s.strip() for s in re.split(r"(?<=[.!?])\s+(?=[A-Z0-9\"'(])", p) if s.strip()]

def split(pages, target=170, overlap=30):
    out, heading, buf, words, page0 = [], "", [], 0, 1
    def flush(keep):
        nonlocal buf, words
        if not buf: return
        text = re.sub(r"\s+", " ", " ".join(buf)).strip()
        if len(text.split(" ")) >= 12: out.append({"p": page0, "h": heading, "t": text})
        if keep:
            kept, w = [], 0
            for s in reversed(buf):
                if w >= overlap: break
                kept.insert(0, s); w += len(s.split(" "))
            buf, words = kept, w
        else:
            buf, words = [], 0
    for page, raw in pages:
        for para in re.split(r"\n\s*\n", clean_pdf_text(raw)):
            p = para.replace("\n", " ").strip()
            if not p: continue
            if looks_like_heading(p):
                flush(False); heading = p[:80]; page0 = page; continue
            if not buf: page0 = page
            for s in sentences(p):
                buf.append(s); words += len(s.split(" "))
                if words >= target: flush(True); page0 = page
    flush(False)
    return out


# ---------- embedding ----------

def embed_all(model_path, texts, threads):
    import numpy as np
    from llama_cpp import Llama
    llm = Llama(model_path=model_path, embedding=True, n_ctx=512, n_batch=512, n_threads=threads, verbose=False)
    vecs = []
    t0 = time.time()
    for i, t in enumerate(texts):
        v = np.array(llm.embed(t, truncate=True), dtype=np.float32)
        if v.ndim > 1: v = v[0]
        v /= (np.linalg.norm(v) or 1.0)
        vecs.append(v)
        if (i + 1) % 20 == 0 or i + 1 == len(texts):
            print(f"\r  passages {i + 1}/{len(texts)}  ({time.time() - t0:.0f} s)", end="", flush=True)
    print()
    return vecs, int((time.time() - t0) * 1000)


# ---------- pack ----------

def build(path, out_dir, model, threads):
    title, pages = read_pdf(path) if path.lower().endswith(".pdf") else read_text(path)
    name = os.path.splitext(os.path.basename(path))[0]
    title = (title or name.replace("_", " ").replace("-", " ")).strip()
    if not pages:
        print(f"  ! {path}: no text found (scanned PDF?) - skipped"); return None
    chunks = split(pages)
    print(f"  {title}: {max(p for p, _ in pages)} pages, {len(chunks)} passages")
    dim, ms, vec_bytes, embedder = 0, 0, b"", None
    if model:
        texts = [DOC_PREFIX + ((c["h"] + ". ") if c["h"] else "") + c["t"] for c in chunks]
        vecs, ms = embed_all(model, texts, threads)
        dim = len(vecs[0]); embedder = EMBEDDER_ID
        vec_bytes = b"".join(struct.pack(f"<{dim}f", *v.tolist()) for v in vecs)
    meta = {"id": str(int(time.time() * 1000)), "title": title, "source": os.path.basename(path),
            "pages": max(p for p, _ in pages), "passages": len(chunks), "embedder": embedder or "",
            "dim": dim, "created": int(time.time() * 1000), "index_ms": ms, "pending": ""}
    os.makedirs(out_dir, exist_ok=True)
    safe = re.sub(r"[^A-Za-z0-9 _-]", "", title).strip() or "book"
    out = os.path.join(out_dir, safe + ".adwenbook")
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("meta.json", json.dumps(meta))
        z.writestr("chunks.json", json.dumps(chunks))
        if vec_bytes: z.writestr("vectors.bin", vec_bytes)
    print(f"  -> {out} ({os.path.getsize(out) // 1024} KB)")
    return out


def main():
    ap = argparse.ArgumentParser(description="Build .adwenbook packs for the Adwen app")
    ap.add_argument("files", nargs="+", help="PDF or .txt textbooks")
    ap.add_argument("--model", help="bge-small-en-v1.5-q8_0.gguf (AI search vectors)")
    ap.add_argument("--keywords-only", action="store_true", help="no vectors, keyword search only")
    ap.add_argument("--out", default="packs", help="output folder (default: packs)")
    ap.add_argument("--threads", type=int, default=os.cpu_count() or 4)
    a = ap.parse_args()
    if not a.model and not a.keywords_only:
        ap.error("give --model path/to/bge-small-en-v1.5-q8_0.gguf, or --keywords-only")
    for f in a.files:
        print(f)
        build(f, a.out, None if a.keywords_only else a.model, a.threads)

if __name__ == "__main__":
    main()
