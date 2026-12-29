"""Check repository Markdown links, section anchors and navigation with Python 3."""
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parents[2]


def documents():
    # Include new pages when running locally, but skip local experiments.
    files = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "*.md"],
        cwd=ROOT,
    ).decode("utf-8").split("\0")
    for name in files:
        if not name or not (ROOT / name).is_file():
            continue
        if name.startswith(("docs/", "pact-", "charts/", "examples/", "tools/", ".opencode/")) or name in {
            "README.md", "AGENTS.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md"
        }:
            yield ROOT / name


def without_examples(text):
    return re.sub(r"^```.*?^```[ \t]*$", "", text, flags=re.M | re.S)


def anchors(text):
    result = set()
    for title in re.findall(r"^#{1,6}\s+(.+)$", text, re.M):
        base = re.sub(r"[^\w -]", "", title.lower().strip()).replace(" ", "-")
        slug = base
        n = 0
        while slug in result:
            n += 1
            slug = f"{base}-{n}"
        result.add(slug)
    return result


def main():
    pages = {p: without_examples(p.read_text(encoding="utf-8")) for p in documents()}
    sections = {p: anchors(text) for p, text in pages.items()}
    links = {p: set() for p in pages}
    errors = []
    count = 0
    for page, text in pages.items():
        for href in re.findall(r"\]\(([^ )\n]+)\)", text):
            url = urlsplit(href)
            if url.scheme or url.netloc:
                continue
            count += 1
            dest = (page.parent / unquote(url.path)).resolve() if url.path else page
            if not dest.is_relative_to(ROOT) or not dest.exists():
                errors.append(f"{page.relative_to(ROOT)}: missing target {href}")
            elif dest in pages:
                links[page].add(dest)
                if url.fragment and unquote(url.fragment) not in sections[dest]:
                    errors.append(f"{page.relative_to(ROOT)}: missing heading {href}")

    seen = set()
    stack = [ROOT / "README.md"]
    while stack:
        page = stack.pop()
        if page not in seen:
            seen.add(page)
            stack.extend(links[page])
    for page in sorted(pages.keys() - seen):
        path = page.relative_to(ROOT)
        if path.parts[0] != ".opencode" and path.name != "AGENTS.md":
            errors.append(f"{path}: no route from README.md")
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print(f"Checked {len(pages)} Markdown files and {count} local links")
    return 0


if __name__ == "__main__":
    sys.exit(main())
