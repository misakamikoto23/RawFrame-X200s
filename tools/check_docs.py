#!/usr/bin/env python3
"""Validate RawFrame HTML-first documentation portal integrity.

Checks every HTML file under docs/ for:
  - HTML5 doctype, lang="zh-CN", <title>, and <meta name="description">
  - Exactly one <h1> and non-skipping heading hierarchy
  - Local href/src file existence and #fragment target validity
  - Manifest registration coverage in docs/assets/site-manifest.js
  - Optional Node.js syntax check for docs/assets/*.js
"""
from __future__ import annotations

import argparse
from html.parser import HTMLParser
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
from urllib.parse import unquote, urlsplit


REPO = Path(__file__).resolve().parents[1]
DOCS = REPO / "docs"
MANIFEST = DOCS / "assets" / "site-manifest.js"


class PageAudit(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.lang: str | None = None
        self.has_description = False
        self.in_title = False
        self.title_parts: list[str] = []
        self.h1_count = 0
        self.headings: list[int] = []
        self.ids: set[str] = set()
        self.links: list[tuple[str, str]] = []  # (attr, raw_url)

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        amap = dict(attrs)
        t = tag.lower()
        if t == "html":
            self.lang = amap.get("lang")
        elif t == "title":
            self.in_title = True
        elif t == "meta" and (amap.get("name") or "").lower() == "description":
            if (amap.get("content") or "").strip():
                self.has_description = True
        elif t in ("h1", "h2", "h3", "h4", "h5", "h6"):
            level = int(t[1])
            self.headings.append(level)
            if level == 1:
                self.h1_count += 1
        elem_id = amap.get("id")
        if elem_id:
            self.ids.add(elem_id)
        for attr in ("href", "src"):
            val = amap.get(attr)
            if val is not None:
                self.links.append((attr, val))

    def handle_endtag(self, tag: str) -> None:
        if tag.lower() == "title":
            self.in_title = False

    def handle_data(self, data: str) -> None:
        if self.in_title:
            self.title_parts.append(data)

    @property
    def title(self) -> str:
        return "".join(self.title_parts).strip()


def load_manifest_paths() -> set[str] | None:
    if not MANIFEST.is_file():
        return None
    text = MANIFEST.read_text(encoding="utf-8")
    return set(re.findall(r'(?:"path"|\bpath)\s*:\s*"([^"]+)"', text))


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate docs/ HTML portal integrity")
    parser.add_argument("--strict-manifest", action="store_true",
                        help="Require every HTML page in docs/ to be registered in site-manifest.js")
    args = parser.parse_args()

    pages = sorted(DOCS.rglob("*.html"))
    if not pages:
        print("FAIL: No HTML pages found under docs/")
        return 1

    audits: dict[Path, PageAudit] = {}
    errors: list[str] = []
    titles: dict[str, Path] = {}

    for page in pages:
        rel = page.relative_to(DOCS).as_posix()
        raw = page.read_text(encoding="utf-8")
        if not raw.lstrip().lower().startswith("<!doctype html>"):
            errors.append(f"{rel}: missing <!doctype html>")
        audit = PageAudit()
        audit.feed(raw)
        audits[page] = audit

        if audit.lang != "zh-CN":
            errors.append(f"{rel}: expected lang='zh-CN', got {audit.lang!r}")
        if not audit.title:
            errors.append(f"{rel}: missing or empty <title>")
        elif audit.title in titles:
            errors.append(f"{rel}: duplicate <title> {audit.title!r} (same as {titles[audit.title].relative_to(DOCS).as_posix()})")
        else:
            titles[audit.title] = page
        if not audit.has_description:
            errors.append(f"{rel}: missing <meta name='description'>")
        if audit.h1_count != 1:
            errors.append(f"{rel}: expected exactly 1 <h1>, found {audit.h1_count}")
        prev = 0
        for lvl in audit.headings:
            if prev and lvl > prev + 1:
                errors.append(f"{rel}: skipped heading level h{prev} -> h{lvl}")
            prev = lvl

    # Validate local href/src and anchors
    for page, audit in audits.items():
        rel = page.relative_to(DOCS).as_posix()
        for attr, url in audit.links:
            if not url or url.startswith(("http://", "https://", "mailto:", "tel:", "data:", "javascript:")):
                continue
            parsed = urlsplit(url)
            path_part = unquote(parsed.path)
            frag = unquote(parsed.fragment)
            if path_part:
                target = (page.parent / path_part).resolve()
                if not target.exists():
                    errors.append(f"{rel}: broken {attr}='{url}' -> {target} not found")
                    continue
            else:
                target = page.resolve()
            if frag:
                if target in audits:
                    if frag not in audits[target].ids:
                        errors.append(f"{rel}: broken anchor '{url}' (id='{frag}' missing in {target.relative_to(DOCS).as_posix()})")
                elif target.is_file() and target.suffix == ".html":
                    content = target.read_text(encoding="utf-8", errors="ignore")
                    if f'id="{frag}"' not in content and f"id='{frag}'" not in content:
                        errors.append(f"{rel}: broken anchor '{url}' (id='{frag}' missing in {target.name})")

    # Check manifest coverage
    manifest_paths = load_manifest_paths()
    if manifest_paths is not None:
        for mp in sorted(manifest_paths):
            if not (DOCS / mp).is_file():
                errors.append(f"site-manifest.js: registered path '{mp}' does not exist")
        if args.strict_manifest:
            for page in pages:
                rel = page.relative_to(DOCS).as_posix()
                if rel not in manifest_paths:
                    errors.append(f"{rel}: page is not registered in docs/assets/site-manifest.js")

    # Optional Node.js syntax check
    node = shutil.which("node")
    if node:
        for js_file in sorted((DOCS / "assets").glob("*.js")):
            proc = subprocess.run([node, "--check", str(js_file)], capture_output=True, text=True)
            if proc.returncode != 0:
                errors.append(f"{js_file.relative_to(DOCS).as_posix()}: JS syntax error: {proc.stderr.strip()}")

    if errors:
        print(f"FAIL: {len(errors)} documentation issue(s) found across {len(pages)} pages:")
        for e in errors:
            print("  -", e)
        return 1

    print(f"PASS: {len(pages)} HTML pages validated (doctype, lang, unique titles, headings, links, anchors, JS).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
