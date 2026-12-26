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

import itertools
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
# A link that leaves the docs: a URL with a scheme, an anchor on the same page, or a path from the site's root.
NOT_RELATIVE = re.compile(r"^([a-z][a-z0-9+.-]*:|#|/)")
# A line that opens a paragraph of prose, not a heading, a block of HTML, an admonition, or an attribute list.
PROSE_START = re.compile(r"^[A-Za-z`*\[]")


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


def nav_entry(item: str | dict, bare_title: str) -> tuple[str, str | list]:
    # A nav item as its title and its value, a page or a section's list. A bare page is its section's index page, which
    # takes the section's title.
    if isinstance(item, str):
        return bare_title, item
    ((title, value),) = item.items()
    return title, value


def nav_pages(nav: list) -> list[Page]:
    # Each page, in the navigation's order, with the top-level section it's in.
    pages = []
    for item in nav:
        title, value = nav_entry(item, item)
        pages.extend(section_pages(title, value, title))
    return pages


def section_pages(title: str, value: str | list, section: str) -> list[Page]:
    if isinstance(value, str):
        return [Page(title, value, section)]
    pages = []
    for item in value:
        child_title, child = nav_entry(item, title)
        pages.extend(section_pages(child_title, child, section))
    return pages


def toggles_fence(match: re.Match | None, fence: str | None) -> bool:
    # Whether a fence line opens a code block, outside one, or closes the one it's in, with that block's character.
    if match is None:
        return False
    return fence is None or match.group(1).startswith(fence)


def prose_flags(lines: list[str]):
    # Each line, with whether it's prose: outside every fenced code block, and not one of its fences.
    fence = None
    for line in lines:
        match = FENCE.match(line)
        if toggles_fence(match, fence):
            fence = None if fence else match.group(1)[0] * 3
            yield line, False
        else:
            yield line, fence is None


def keeps_fragment(bang: str, fragment: str) -> bool:
    # A link keeps the section it names, and an image drops the theme its #only-dark names.
    if not fragment:
        return False
    return not (bang and fragment.startswith("only-"))


def front_matter_description(source: str) -> str:
    front_matter = FRONT_MATTER.match(source)
    meta = yaml.safe_load(front_matter.group(1)) if front_matter else None
    if not isinstance(meta, dict):
        return ""
    return " ".join(str(meta.get("description", "")).split())


def ends_paragraph(line: str, paragraph: list[str]) -> bool:
    # A blank line or an attribute list ends a paragraph that has begun.
    if not paragraph:
        return False
    return not line or line.startswith("{")


def opening_paragraph(lines: list[str]) -> list[str]:
    # The lines of the paragraph after the page's title, or none when something else, such as a section, comes first.
    body = itertools.dropwhile(lambda line: not line.startswith("# "), lines)
    next(body, None)
    paragraph: list[str] = []
    for line in (line.strip() for line in body):
        if ends_paragraph(line, paragraph):
            break
        if line:
            paragraph.append(line)
    if paragraph and not PROSE_START.match(paragraph[0]):
        return []
    return paragraph


def first_sentence(text: str) -> str:
    plain = BOLD.sub(r"\1", MD_LINK_TEXT.sub(r"\1", " ".join(opening_paragraph(text.split("\n")))))
    return SENTENCE_END.split(plain, maxsplit=1)[0]


def snippet_resolver(config: dict):
    options = config["project"]["markdown_extensions"]["pymdownx"]["snippets"]
    settings = {
        "base_path": [str((SITE_SRC / path).resolve()) for path in options.get("base_path", ["."])],
        "check_paths": options.get("check_paths", False),
        "dedent_subsections": options.get("dedent_subsections", False),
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
        text = self.resolve(FRONT_MATTER.sub("", (DOCS / page.source).read_text(), count=1))
        lines = [self.prose_line(page, line) if prose else line for line, prose in prose_flags(text.split("\n"))]
        # A snippet's blank lines take the indentation of the tab it's in.
        result = "\n".join(line.rstrip() for line in lines if line is not None).strip() + "\n"
        if MARKER in result:
            self.errors.append(f"{page.source}: a {MARKER} snippet marker is left after resolving its snippets")
        return result

    def prose_line(self, page: Page, line: str) -> str | None:
        # A line of prose with its links pointing at the site, or None for the light theme's copy of an image.
        if LIGHT_ONLY_IMAGE.match(line):
            return None
        return LINK.sub(lambda m: self.rewrite_link(page, m), line)

    def rewrite_link(self, page: Page, match: re.Match) -> str:
        bang, text, target, title, attributes = match.groups()
        if NOT_RELATIVE.match(target):
            return match.group(0)
        path, _, fragment = target.partition("#")
        url = self.target_url(page, target, path)
        if url is None:
            return match.group(0)
        if keeps_fragment(bang, fragment):
            url += "#" + fragment
        # An image's attribute list sizes it on the site, and only adds noise here.
        tail = "" if bang else (attributes or "")
        return f"{bang}[{text}]({url}{title or ''}){tail}"

    def target_url(self, page: Page, target: str, path: str) -> str | None:
        # Where a relative link's path is on the site: a page's Markdown, or any other file as it is. None, noted as an
        # error, for a page that doesn't exist.
        resolved = posixpath.normpath(posixpath.join(posixpath.dirname(page.source), path))
        if not path.endswith(".md"):
            return self.site_url + resolved
        linked = self.by_source.get(resolved)
        if linked is not None:
            return self.markdown_url(linked)
        if (DOCS / resolved).is_file():
            return self.site_url + Page("", resolved, "").url + "index.md"
        self.errors.append(f"{page.source}: a link to {target}, which isn't a page")
        return None

    def summary(self, page: Page) -> str:
        # The page's description, from its front matter, which its link previews give too, or the first sentence of its
        # first paragraph, if it opens with one before its first section.
        source = (DOCS / page.source).read_text()
        return front_matter_description(source) or first_sentence(FRONT_MATTER.sub("", source, count=1))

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
