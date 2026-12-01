#!/usr/bin/env python3
# Write the docs site's Markdown for LLMs into the built site: each page as index.md beside its index.html, llms.txt
# (the repository's llms.txt, then a link to each page's Markdown), and llms-full.txt (every page but the demos', in
# one file). A page's snippets are resolved, so its Markdown holds the code the page shows, where its source holds only
# --8<-- markers, and its relative links and images point at the site.
#
# `make build-site` runs it after `zensical build`, from website/prometheus-proxy in the site's uv environment, so the
# snippets resolve with the pymdown-extensions Zensical builds with, and with zensical.toml's own snippet settings.
# It fails on a page in the navigation the build didn't write, a page the navigation leaves out, a link to a page that
# doesn't exist, and a snippet marker left in the output.

import posixpath
import re
import sys
import tomllib
from dataclasses import dataclass
from pathlib import Path

import markdown
import yaml

REPO = Path(__file__).resolve().parents[1]
SITE_SRC = REPO / "website" / "prometheus-proxy"
DOCS = SITE_SRC / "docs"
SITE = SITE_SRC / "site"
HEADER = REPO / "llms.txt"

# Sections whose pages llms.txt lists as optional, and llms-full.txt leaves out: each demo's walkthrough.
OPTIONAL_SECTIONS = {"Demos"}

# Pages that only send the reader elsewhere: listed by where they send, and given no Markdown.
REDIRECTS = {"api.md": "kdocs/"}

MARKER = "--8<--"
FENCE = re.compile(r"^\s*(`{3,}|~{3,})")
FRONT_MATTER = re.compile(r"\A---\n(.*?)\n---\n", re.S)
# A Markdown link or image: [text](target "title"), with an attribute list after it, as an image has.
LINK = re.compile(r'(!?)\[((?:[^\[\]]|\[[^\]]*\])*)\]\(([^)\s]+)(\s+"[^"]*")?\)(\{[^}\n]*\})?')
LIGHT_ONLY_IMAGE = re.compile(r"^\s*!\[[^\]]*\]\([^)]*#only-light\)(\{[^}\n]*\})?\s*$")
SENTENCE_END = re.compile(r"(?<=[.!?])\s+(?=[A-Z`\[(])")
MD_LINK_TEXT = re.compile(r"\[([^\]]*)\]\([^)]*\)")
BOLD = re.compile(r"\*\*([^*]+)\*\*")


@dataclass(frozen=True)
class Page:
    title: str
    source: str  # the page's path under docs/
    section: str  # the top-level section of the navigation it's in

    @property
    def url(self) -> str:
        # The page's URL relative to the site, as Zensical writes it: foo.md at foo/, a/index.md at a/.
        stem = self.source.removesuffix(".md")
        if stem == "index":
            return ""
        return stem.removesuffix("/index") + "/"


def nav_pages(nav: list, section: str | None = None, section_title: str | None = None) -> list[Page]:
    pages = []
    for item in nav:
        if isinstance(item, str):
            # A section's bare page is its index page, which takes the section's title.
            pages.append(Page(section_title or item, item, section or section_title or item))
            continue
        ((title, value),) = item.items()
        if isinstance(value, str):
            pages.append(Page(title, value, section or title))
        else:
            pages.extend(nav_pages(value, section or title, title))
    return pages


def snippet_resolver(config: dict):
    options = config["project"]["markdown_extensions"]["pymdownx"]["snippets"]
    settings = {
        "base_path": [str((SITE_SRC / path).resolve()) for path in options.get("base_path", ["."])],
        "check_paths": options.get("check_paths", False),
    }

    def resolve(text: str) -> str:
        md = markdown.Markdown(extensions=["pymdownx.snippets"], extension_configs={"pymdownx.snippets": settings})
        return "\n".join(md.preprocessors["snippet"].run(text.split("\n")))

    return resolve


class Exporter:
    def __init__(self, pages: list[Page], site_url: str, resolve):
        self.pages = pages
        self.site_url = site_url
        self.resolve = resolve
        self.by_source = {page.source: page for page in pages}
        self.errors: list[str] = []

    def markdown_url(self, page: Page) -> str:
        return self.site_url + REDIRECTS.get(page.source, page.url + "index.md")

    def html_url(self, page: Page) -> str:
        return self.site_url + REDIRECTS.get(page.source, page.url)

    def page_markdown(self, page: Page) -> str:
        text = FRONT_MATTER.sub("", (DOCS / page.source).read_text(), count=1)
        text = self.resolve(text)
        lines = []
        in_fence = None
        for line in text.split("\n"):
            out = line
            fence = FENCE.match(line)
            if fence and (in_fence is None or fence.group(1).startswith(in_fence)):
                in_fence = None if in_fence else fence.group(1)[0] * 3
            elif in_fence is None:
                if LIGHT_ONLY_IMAGE.match(line):
                    continue
                out = LINK.sub(lambda m: self.rewrite_link(page, m), line)
            # A snippet's blank lines take the indentation of the tab it's in.
            lines.append(out.rstrip())
        result = "\n".join(lines).strip() + "\n"
        if MARKER in result:
            self.errors.append(f"{page.source}: a {MARKER} snippet marker is left after resolving its snippets")
        return result

    def rewrite_link(self, page: Page, match: re.Match) -> str:
        bang, text, target, title, attributes = match.groups()
        if re.match(r"^([a-z][a-z0-9+.-]*:|#|/)", target):
            return match.group(0)
        path, _, fragment = target.partition("#")
        resolved = posixpath.normpath(posixpath.join(posixpath.dirname(page.source), path))
        if path.endswith(".md"):
            linked = self.by_source.get(resolved)
            if linked is None:
                if not (DOCS / resolved).is_file():
                    self.errors.append(f"{page.source}: a link to {target}, which isn't a page")
                    return match.group(0)
                url = self.site_url + Page("", resolved, "").url + "index.md"
            else:
                url = self.markdown_url(linked)
        else:
            url = self.site_url + resolved
        if fragment and not (bang and fragment.startswith("only-")):
            url += "#" + fragment
        # An image's attribute list sizes it on the site, and only adds noise here.
        tail = "" if bang else (attributes or "")
        return f"{bang}[{text}]({url}{title or ''}){tail}"

    def summary(self, page: Page) -> str:
        # The page's description, from its front matter, which its link previews give too, or the first sentence of its
        # first paragraph, if it opens with one before its first section.
        source = (DOCS / page.source).read_text()
        front_matter = FRONT_MATTER.match(source)
        meta = yaml.safe_load(front_matter.group(1)) if front_matter else None
        if isinstance(meta, dict) and meta.get("description"):
            return " ".join(str(meta["description"]).split())
        text = FRONT_MATTER.sub("", source, count=1)
        paragraph: list[str] = []
        seen_title = False
        for line in text.split("\n"):
            if line.startswith("# "):
                seen_title = True
                continue
            if not seen_title:
                continue
            stripped = line.strip()
            if not stripped:
                if paragraph:
                    break
                continue
            if paragraph and stripped.startswith("{"):
                break
            if not paragraph and not re.match(r"^[A-Za-z`*\[]", stripped):
                return ""
            paragraph.append(stripped)
        plain = BOLD.sub(r"\1", MD_LINK_TEXT.sub(r"\1", " ".join(paragraph)))
        return SENTENCE_END.split(plain, maxsplit=1)[0]

    def write_pages(self) -> dict[Page, str]:
        written = {}
        for page in self.pages:
            if page.source in REDIRECTS:
                continue
            html = SITE / page.url / "index.html"
            if not html.is_file():
                self.errors.append(f"{page.source}: the build wrote no {html.relative_to(SITE_SRC)}")
                continue
            content = self.page_markdown(page)
            (SITE / page.url / "index.md").write_text(content)
            written[page] = content
        return written

    def llms_txt(self) -> str:
        header = HEADER.read_text().rstrip() + "\n"
        if MARKER in header:
            self.errors.append(f"{HEADER.name}: a {MARKER} snippet marker, which only the site's pages resolve")
        sections: dict[str, list[Page]] = {}
        for page in self.pages:
            sections.setdefault(page.section, []).append(page)
        parts = [header]
        optional = []
        for section, pages in sections.items():
            entries = [self.entry(page) for page in pages]
            if section in OPTIONAL_SECTIONS:
                optional.extend(entries)
            else:
                parts.append(f"\n## Docs: {section}\n\n" + "\n".join(entries) + "\n")
        if optional:
            parts.append("\n## Optional\n\n" + "\n".join(optional) + "\n")
        return "".join(parts)

    def entry(self, page: Page) -> str:
        summary = "" if page.source in REDIRECTS else self.summary(page)
        return f"- [{page.title}]({self.markdown_url(page)})" + (f": {summary}" if summary else "")

    def llms_full_txt(self, written: dict[Page, str]) -> str:
        # The repository's llms.txt to its first section, then every page but the optional ones, each with its URL.
        intro = HEADER.read_text().split("\n## ", 1)[0].rstrip() + "\n"
        parts = [intro]
        for page, content in written.items():
            if page.section in OPTIONAL_SECTIONS:
                continue
            parts.append(f"\n---\n\nSource: {self.html_url(page)}\n\n{content}")
        return "".join(parts)


def unlisted_pages(pages: list[Page]) -> list[str]:
    listed = {page.source for page in pages}
    sources = (path.relative_to(DOCS).as_posix() for path in DOCS.rglob("*.md"))
    return sorted(source for source in sources if source not in listed and not source.startswith("vendor/"))


def main() -> int:
    config = tomllib.loads((SITE_SRC / "zensical.toml").read_text())
    project = config["project"]
    site_url = project["site_url"].rstrip("/") + "/"
    pages = nav_pages(project["nav"])
    redirected = set(project.get("plugins", {}).get("redirects", {}).get("redirect_maps", {}))
    exporter = Exporter(pages, site_url, snippet_resolver(config))
    exporter.errors.extend(
        f"{source}: not in zensical.toml's nav, so llms.txt leaves it out"
        for source in unlisted_pages(pages)
        if source not in redirected
    )
    written = exporter.write_pages()
    llms = exporter.llms_txt()
    full = exporter.llms_full_txt(written)
    if exporter.errors:
        for error in exporter.errors:
            print(f"ERROR: {error}", file=sys.stderr)
        return 1
    (SITE / "llms.txt").write_text(llms)
    (SITE / "llms-full.txt").write_text(full)
    print(f"Wrote llms.txt, llms-full.txt ({len(full) // 1024} KiB), and {len(written)} pages' index.md")
    return 0


if __name__ == "__main__":
    sys.exit(main())
